package dev.fe.m0a

import android.graphics.SurfaceTexture
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.Matrix
import fe.core.RenderGraph
import fe.core.Transform2D

/**
 * Compositor OpenGL ES 2.0: desenha as camadas de vídeo como quads
 * texturizados com opacidade e transformação (o "grafo de render" do :core
 * materializado em Android). O mesmo grafo alimenta o export H.264
 * (composição para a Surface do encoder MediaCodec).
 *
 * Correcções da auditoria M0-A.1 (ronda 2):
 *  - PROJECÇÃO: o quad 0..1 ia directo ao NDC (um quarto do ecrã). Agora
 *    uMvp mapeia o canvas unitário [0..1]² para o rectângulo completo do
 *    target com letterbox (aspect-fit) — y cresce para cima, igual à
 *    relação aPos/aTexCoord anterior, pelo que a orientação da textura
 *    (matrix da SurfaceTexture) se mantém;
 *  - PIVOT: só na matriz da camada (T(pivot)·R·S·T(-pivot)·T(translate)),
 *    o vertex shader não subtrai 0.5 (o pivot duplo deslocava tudo);
 *  - ASPECT RATIO: viewport(tw,th) recalcula a projecção para o canvas de
 *    composição (grafo) caber no target real sem distorção (preview tem
 *    outra dimensão que 960×540);
 *  - ALPHA PREMULTIPLICADO no fragment shader: vec4(c.rgb*uOpacity,
 *    c.a*uOpacity) — o blend (ONE, ONE_MINUS_SRC_ALPHA) exige src
 *    premultiplicado; antes saía rgb não multiplicado (halo/preto nos
 *    overlays).
 */
class GlRenderer(private val graph: RenderGraph? = null) {

    // ---------------------------------------------------------------- shaders
    private val vsSource = """
        attribute vec4 aPos;          // quad unit 0..1 (canvas de composição)
        attribute vec2 aTexCoord;
        uniform mat4 uMvp;            // canvas unit -> NDC (aspect-fit do target)
        uniform mat4 uLayer;          // transformação da camada (pivot incluído)
        uniform mat4 uStTex;          // SurfaceTexture matrix (OES)
        varying vec2 vTexCoord;
        void main() {
            gl_Position = uMvp * (uLayer * vec4(aPos.xy, 0.0, 1.0));
            vTexCoord = (uStTex * vec4(aTexCoord, 0.0, 1.0)).xy;
        }
    """.trimIndent()

    private val fsSource = """
        #extension GL_OES_EGL_image_external : require
        precision mediump float;
        uniform samplerExternalOES uTexture;
        uniform float uOpacity;
        varying vec2 vTexCoord;
        void main() {
            vec4 c = texture2D(uTexture, vTexCoord);
            gl_FragColor = vec4(c.rgb * uOpacity, c.a * uOpacity);
        }
    """.trimIndent()

    private var program = 0
    private var aPos = 0
    private var aTexCoord = 0
    private var uMvp = 0
    private var uLayer = 0
    private var uOpacity = 0
    private var uStTex = 0
    private var uSampler = 0

    // quad unit: 2 triângulos, coords de textura normais (OES external usa matrix)
    private val quadPos = floatArrayOf(
        0f, 0f, 1f, 0f, 0f, 1f,
        0f, 1f, 1f, 0f, 1f, 1f,
    )
    private val quadUv = floatArrayOf(
        0f, 0f, 1f, 0f, 0f, 1f,
        0f, 1f, 1f, 0f, 1f, 1f,
    )

    private var quadPosBuf = 0
    private var quadUvBuf = 0
    private val mvp = FloatArray(16)
    private val stMatrix = FloatArray(16)
    private var glSetupComplete = false

    /** Canvas de composição (aspect ratio a preservar no target). */
    private var canvasW: Int = graph?.outputWidth ?: 960
    private var canvasH: Int = graph?.outputHeight ?: 540

    // ------------------------------------------------------------ texturas OES
    /** slot -> GL texture object name (uma textura externa por camada). */
    private val externalTextures = HashMap<Int, Int>()
    private val attachedSlots = HashSet<Int>()

    fun setup() {
        program = GlUtil.buildProgram(vsSource, fsSource)
        aPos = GLES20.glGetAttribLocation(program, "aPos")
        aTexCoord = GLES20.glGetAttribLocation(program, "aTexCoord")
        uMvp = GLES20.glGetUniformLocation(program, "uMvp")
        uLayer = GLES20.glGetUniformLocation(program, "uLayer")
        uOpacity = GLES20.glGetUniformLocation(program, "uOpacity")
        uStTex = GLES20.glGetUniformLocation(program, "uStTex")
        uSampler = GLES20.glGetUniformLocation(program, "uTexture")

        quadPosBuf = GlUtil.newFloatBuffer(quadPos)
        quadUvBuf = GlUtil.newFloatBuffer(quadUv)
        updateProjection(canvasW, canvasH, canvasW, canvasH)
        glSetupComplete = true
    }

    /** Define o canvas de composição (aspect a preservar). */
    fun canvas(w: Int, h: Int) {
        canvasW = w; canvasH = h
        if (glSetupComplete) updateProjection(canvasW, canvasH, canvasW, canvasH)
    }

    /**
     * Anexa a SurfaceTexture ao contexto GL actual (uma única vez) e
     * devolve o nome da textura OES. Cria a textura se necessário.
     */
    private fun ensureAttached(st: SurfaceTexture, slot: Int): Int {
        if (!attachedSlots.contains(slot)) {
            var tex = externalTextures[slot]
            if (tex == null) {
                tex = GlUtil.createExternalOesTexture()
                externalTextures[slot] = tex
            }
            st.attachToGLContext(tex)
            attachedSlots.add(slot)
        }
        return externalTextures[slot]!!
    }

    /**
     * Anexa a SurfaceTexture ao contexto GL actual (idempotente) — p/ quem
     * precisa de consumir frames (updateTexImage) ANTES do 1º draw
     * (ex.: decodeFrameAt aquece frames sem desenhar).
     */
    fun attach(fs: FrameSurface) {
        if (!glSetupComplete) setup()
        ensureAttached(fs.surfaceTexture, fs.slot)
    }

    /** Desenha uma camada (wrapper de drawSurface com o FrameSurface da camada). */
    fun drawLayer(layer: VideoLayer, opacity: Float, transform: Transform2D) {
        drawSurface(layer.frameSurface, opacity, transform)
    }

    /**
     * Desenha a SurfaceTexture dada com [opacity] e [transform] no target
     * actual. updateTexImage() só é chamado quando há frame disponível
     * (OnFrameAvailableListener) — o resto redesenha a textura corrente.
     */
    fun drawSurface(fs: FrameSurface, opacity: Float, transform: Transform2D) {
        if (!glSetupComplete) setup()
        GLES20.glUseProgram(program)

        val tex = ensureAttached(fs.surfaceTexture, fs.slot)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, tex)
        GLES20.glUniform1i(uSampler, 0)

        if (fs.frameAvailable) {
            fs.surfaceTexture.updateTexImage()
            fs.consume()
        }
        fs.surfaceTexture.getTransformMatrix(stMatrix)

        val layerMat = transformMatrix(transform)
        GLES20.glUniformMatrix4fv(uLayer, 1, false, layerMat, 0)
        GLES20.glUniformMatrix4fv(uMvp, 1, false, mvp, 0)
        GLES20.glUniformMatrix4fv(uStTex, 1, false, stMatrix, 0)
        GLES20.glUniform1f(uOpacity, opacity)

        GlUtil.bindAttrib(quadPosBuf, aPos, 2)
        GlUtil.bindAttrib(quadUvBuf, aTexCoord, 2)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLES, 0, 6)
        GlUtil.unbindAttrib(aPos)
        GlUtil.unbindAttrib(aTexCoord)
    }

    // ------------------------------------------------------------- matrizes
    /** Converte Transform2D (translate/scale/rotate com pivot) em mat4. */
    fun transformMatrix(t: Transform2D): FloatArray {
        // T(translate) · T(pivot) · R · S · T(-pivot)
        val m = FloatArray(16)
        Matrix.setIdentityM(m, 0)
        Matrix.translateM(m, 0, t.translateX, t.translateY, 0f)
        Matrix.translateM(m, 0, t.pivotX, t.pivotY, 0f)
        if (t.rotationDegrees != 0f) Matrix.rotateM(m, 0, t.rotationDegrees, 0f, 0f, 1f)
        if (t.scale != 1f) Matrix.scaleM(m, 0, t.scale, t.scale, 1f)
        Matrix.translateM(m, 0, -t.pivotX, -t.pivotY, 0f)
        return m
    }

    /**
     * MVP: canvas [0..1]² -> rectângulo aspect-fit centrado no NDC
     * (letterbox quando o target tem outro aspect ratio).
     * x=0..1 -> -hx..+hx ; y=0..1 -> -hy..+hy (y cresce para cima, como
     * antes, para não inverter a textura relativamente ao aTexCoord).
     */
    private fun updateProjection(cw: Int, ch: Int, targetW: Int, targetH: Int) {
        val canvasAspect = cw.toFloat() / ch.toFloat().coerceAtLeast(1f)
        val targetAspect = targetW.toFloat() / targetH.toFloat().coerceAtLeast(1f)
        val hx = if (canvasAspect >= targetAspect) 1f else canvasAspect / targetAspect
        val hy = if (canvasAspect <= targetAspect) 1f else targetAspect / canvasAspect
        java.util.Arrays.fill(mvp, 0f)
        mvp[0] = 2f * hx; mvp[5] = 2f * hy; mvp[10] = 1f; mvp[15] = 1f
        mvp[12] = -hx;  mvp[13] = -hy
    }

    /** Viewport do target + projecção com aspect-fit do canvas de composição. */
    fun viewport(targetW: Int, targetH: Int) {
        GLES20.glViewport(0, 0, targetW, targetH)
        updateProjection(canvasW, canvasH, targetW, targetH)
    }

    fun clear() {
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
    }

    fun release() {
        // texturas OES pertencem a quem criou as SurfaceTexture: aqui
        // libertamos as nossas; detach de SurfaceTexture é feito no release
        // da camada quando a textura ainda existe.
        externalTextures.values.forEach { GlUtil.deleteTexture(it) }
        externalTextures.clear()
        attachedSlots.clear()
        if (program != 0) GLES20.glDeleteProgram(program)
        if (quadPosBuf != 0) GlUtil.deleteBuffer(quadPosBuf)
        if (quadUvBuf != 0) GlUtil.deleteBuffer(quadUvBuf)
        glSetupComplete = false
    }

    /** blend premultiplied alpha (decoder OES devolve RGB premultiplicado). */
    fun enableBlending() {
        GLES20.glEnable(GLES20.GL_BLEND)
        GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA)
    }
}
