package dev.fe.m0a

import android.graphics.SurfaceTexture
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.Matrix
import fe.core.RenderGraph
import fe.core.Transform2D

/**
 * Compositor OpenGL ES 2.0: desenha as 3 camadas de vídeo como quads
 * texturizados com opacidade e transformação (o "grafo de render" do :core
 * materializado em Android). O mesmo grafo alimenta o export H.264
 * (composição para a Surface do encoder MediaCodec).
 *
 * M0-A.1 (correcções do ecrã preto):
 *  - shader usa samplerExternalOES + texture matrix da SurfaceTexture
 *    (obrigatório para decodificar para textura via MediaCodec);
 *  - attachToGLContext é feito UMA vez por camada no contexto actual,
 *    não a cada frame (a 2ª chamada lançava IllegalStateException);
 *  - externalTex devolve o id GL real, não o slot;
 *  - drawLayer usa blend premultiplied (ONE, ONE_MINUS_SRC_ALPHA).
 */
class GlRenderer(private val graph: RenderGraph) {

    // ---------------------------------------------------------------- shaders
    private val vsSource = """
        attribute vec4 aPos;          // unit quad 0..1
        attribute vec2 aTexCoord;
        uniform mat4 uMvp;            // camera ortográfica
        uniform mat4 uLayer;          // transformação da camada
        uniform mat4 uStTex;          // SurfaceTexture matrix (OES)
        varying vec2 vTexCoord;
        void main() {
            vec4 world = uLayer * vec4(aPos.xy - 0.5, 0.0, 1.0); // centro no pivot
            gl_Position = uMvp * (world + vec4(0.5, 0.5, 0.0, 0.0));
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
            gl_FragColor = vec4(c.rgb, c.a * uOpacity);
        }
    """.trimIndent()

    private var program = 0
    private var aPos = 0
    private var aTexCoord = 0
    private var uMvp = 0
    private var uLayer = 0
    private var uOpacity = 0
    private var uStTex = 0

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

        quadPosBuf = GlUtil.newFloatBuffer(quadPos)
        quadUvBuf = GlUtil.newFloatBuffer(quadUv)

        Matrix.setIdentityM(mvp, 0)  // ortho 0..1 já está no espaço unit
        glSetupComplete = true
    }

    /**
     * Anexa a SurfaceTexture da camada ao contexto GL actual (uma única
     * vez) e devolve o nome da textura OES. Cria a textura se necessário.
     */
    private fun ensureAttached(layer: VideoLayer): Int {
        val key = layer.slot
        if (!attachedSlots.contains(key)) {
            var tex = externalTextures[key]
            if (tex == null) {
                tex = GlUtil.createExternalOesTexture()
                externalTextures[key] = tex
            }
            layer.surfaceTexture.attachToGLContext(tex)
            attachedSlots.add(key)
        }
        return externalTextures[key]!!
    }

    /** Desenha a camada [layer] com [opacity] e [transform] no target actual. */
    fun drawLayer(layer: VideoLayer, opacity: Float, transform: Transform2D) {
        if (!glSetupComplete) setup()
        GLES20.glUseProgram(program)

        val tex = ensureAttached(layer)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, tex)
        GLES20.glUniform1i(uTextureSampler(), 0)

        layer.surfaceTexture.updateTexImage()
        layer.surfaceTexture.getTransformMatrix(stMatrix)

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

    private fun uTextureSampler(): Int {
        // cached lookup; sampler uniform existe no fragment shader
        if (samplerLoc == -2) samplerLoc = GLES20.glGetUniformLocation(program, "uTexture")
        return samplerLoc
    }
    private var samplerLoc = -2

    // ------------------------------------------------------------- matrizes
    /** Converte Transform2D (translate/scale/rotate) em mat4 column-major. */
    fun transformMatrix(t: Transform2D): FloatArray {
        val m = FloatArray(16)
        Matrix.setIdentityM(m, 0)
        Matrix.translateM(m, 0, t.pivotX, t.pivotY, 0f)
        if (t.rotationDegrees != 0f) Matrix.rotateM(m, 0, t.rotationDegrees, 0f, 0f, 1f)
        if (t.scale != 1f) Matrix.scaleM(m, 0, t.scale, t.scale, 1f)
        Matrix.translateM(m, 0, -t.pivotX, -t.pivotY, 0f)
        if (t.translateX != 0f || t.translateY != 0f) {
            Matrix.translateM(m, 0, t.translateX, t.translateY, 0f)
        }
        return m
    }

    /** Configura viewport para o tamanho de saída (540p preview / 1080p export). */
    fun viewport(w: Int, h: Int) {
        GLES20.glViewport(0, 0, w, h)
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
