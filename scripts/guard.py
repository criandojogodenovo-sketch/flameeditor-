#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
GUARDA — protecção dos testes e limiares do flameeditor-.

Corre na CI em CADA pull request e FALHA o PR quando:

  1. um ficheiro de teste existente é APAGADO;
  2. um ficheiro de teste existente PERDE LINHAS (qualquer modificação
     aparece como -/+; só ADIÇÕES puras são permitidas — acrescentar
     testes é legal, alterar/apagar/afrouxar não é);
  3. aparece @Ignore em linhas adicionadas (qualquer ficheiro);
  4. scripts/guard.py, scripts/*.py da guarda ou .github/workflows/
     perdem linhas ou são apagados (ninguém desarma a guarda por PR);
  5. um ficheiro de teste muda de modo executável (tampering).

Uma alteração JUSTIFICADA fica para o PROPRIETÁRIO aprovar: aplicar a
label "guarda-aprovada" ao PR degrada 1/2/4/5 para AVISOS (o @Ignore em
ficheiros de teste continua a falhar — ignora-se um teste apenas por
decisão directa do proprietário, nunca por label).  A label deve ser
aplicada SÓ depois de ler o diff listado pelo guarda.

Uso (CI):  BASE_REF=main HEAD_SHA=<sha> PR_NUMBER=<n> GH_TOKEN=<t> \
           GITHUB_REPOSITORY=<owner/repo> python3 scripts/guard.py
Local:     python3 scripts/guard.py --base origin/main [--head HEAD]
"""

import json
import os
import re
import subprocess
import sys
import urllib.request

# ------------------------------------------------------------------ padrões
TEST_PATH = re.compile(r'(^|/)(test|androidTest)/')
TEST_NAME = re.compile(r'(Test\.kt|Test\.java|_test\.(cpp|c|h)$)')
GUARD_SELF = 'scripts/guard.py'
WORKFLOWS = '.github/workflows/'
IGNORE_MARK = re.compile(r'@Ignore')
APPROVAL_LABEL = 'guarda-aprovada'


def run(cmd):
    p = subprocess.run(cmd, shell=True, capture_output=True, text=True)
    if p.returncode != 0:
        sys.stderr.write(p.stderr)
        raise SystemExit(f"guarda: comando falhou: {cmd}")
    return p.stdout


def git(*args):
    return run(f"git {' '.join(args)}")


def is_test_path(path):
    return bool(TEST_PATH.search(path) or TEST_NAME.search(path))


def label_approved():
    """True se o PR tem a label de aprovação do proprietário."""
    number = os.environ.get('PR_NUMBER', '').strip()
    repo = os.environ.get('GITHUB_REPOSITORY', '').strip()
    token = os.environ.get('GH_TOKEN', '').strip()
    if not number or not repo or not token:
        return False
    url = f"https://api.github.com/repos/{repo}/issues/{number}/labels"
    req = urllib.request.Request(url, headers={
        'Authorization': f'token {token}',
        'Accept': 'application/vnd.github+json',
    })
    try:
        with urllib.request.urlopen(req, timeout=15) as r:
            labels = [l['name'] for l in json.load(r)]
        return APPROVAL_LABEL in labels
    except Exception as e:  # sem rede/sem permissão => não aprova
        print(f"guarda: não consegui ler as labels do PR ({e})")
        return False


def main():
    # ------------------------------------------------------------ resolver base
    if '--base' in sys.argv:
        base = sys.argv[sys.argv.index('--base') + 1]
        head = 'HEAD'
        if '--head' in sys.argv:
            head = sys.argv[sys.argv.index('--head') + 1]
    else:
        base_ref = os.environ.get('BASE_REF', 'main').strip()
        head = os.environ.get('HEAD_SHA', 'HEAD').strip()
        git(f'fetch origin "{base_ref}" --quiet')
        base = f'origin/{base_ref}'

    merge_base = git(f'merge-base {base} {head}').strip()
    if not merge_base:
        raise SystemExit("guarda: merge-base vazio — base/head inválidas")
    print(f"guarda: base {base} @ {merge_base[:10]}  head {head[:10]}")

    # ------------------------------------------------------------------- diff
    raw = git(f'diff --raw --no-renames {merge_base} {head}')
    violations = []      # (nível, mensagem) — nível: VIOLACAO | VIOLACAO_SEM_LABEL
    apagados_testes = 0
    linhas_testes_removidas = 0
    ignore_adds = 0
    guard_tamper = 0

    for linha in raw.splitlines():
        if not linha.strip():
            continue
        # formato: :<modo-velho> <modo-novo> <sha> <sha> <estado>\t<caminho>
        partes = linha.split('\t')
        if len(partes) != 2:
            continue
        meta, caminho = partes
        campos = meta.split()
        if len(campos) < 5:
            continue
        modo_velho = campos[0].lstrip(':')
        modo_novo = campos[1]
        estado = campos[4]
        caminho = caminho.strip('"')

        protegido_teste = is_test_path(caminho)
        protegido_guarda = (caminho == GUARD_SELF or caminho.startswith(WORKFLOWS))

        if not (protegido_teste or protegido_guarda):
            continue  # ficheiros normais: @Ignore é verificado à parte (abaixo)

        if estado == 'D':
            if protegido_teste:
                apagados_testes += 1
                violations.append(('VIOLACAO', f'teste APAGADO: {caminho}'))
            if protegido_guarda:
                guard_tamper += 1
                violations.append(('VIOLACAO', f'GUARDA desarmada — ficheiro apagado: {caminho}'))
            continue

        # modo executável retirado a ficheiro protegido = tampering
        if modo_velho.startswith('100') and modo_novo.startswith('100') and modo_velho != modo_novo:
            if protegido_guarda:
                guard_tamper += 1
                violations.append(('VIOLACAO',
                    f'GUARDA desarmada — modo do ficheiro alterado ({modo_velho}->{modo_novo}): {caminho}'))
            elif protegido_teste:
                violations.append(('VIOLACAO',
                    f'teste com modo de ficheiro alterado ({modo_velho}->{modo_novo}): {caminho}'))

        # linhas removidas em ficheiro protegido
        diff = git(f'diff --unified=0 {merge_base} {head} -- "{caminho}"')
        removidas = [l for l in diff.splitlines()
                     if l.startswith('-') and not l.startswith('---')]
        if removidas:
            onde = 'TESTE' if protegido_teste else 'GUARDA/WORKFLOW'
            amostra = removidas[0][:90]
            if protegido_teste:
                linhas_testes_removidas += len(removidas)
            else:
                guard_tamper += 1
            violations.append(('VIOLACAO',
                f'{onde} alterado ({len(removidas)} linhas removidas): {caminho}  ex.: {amostra}'))

    # @Ignore em linhas ADICIONADAS — em qualquer ficheiro do diff.
    # scripts/ e .github/ estão ISENTOS (o guarda e os workflows referem
    # "@Ignore" na documentação; anotações em Python/YAML não desligam
    # testes Kotlin).
    diff_all = git(f'diff --unified=0 {merge_base} {head}')
    ficheiro_actual = ''
    for l in diff_all.splitlines():
        if l.startswith('+++ b/'):
            ficheiro_actual = l[6:]
        elif l.startswith('+') and not l.startswith('+++'):
            if ficheiro_actual.startswith('scripts/') or ficheiro_actual.startswith(WORKFLOWS):
                continue
            if IGNORE_MARK.search(l):
                ignore_adds += 1
                # em ficheiro de teste é PROIBIDO mesmo com label;
                # fora de testes degrada com label
                nivel = 'VIOLACAO_SEM_LABEL' if is_test_path(ficheiro_actual) else 'VIOLACAO'
                violations.append((nivel,
                    f'@Ignore acrescentado: {ficheiro_actual}: {l[:80]}'))

    # ------------------------------------------------------------------ veredicto
    aprovado = label_approved()
    print()
    print('== GUARDA — relatório do diff ==')
    if not violations:
        print('OK: nenhum teste apagado/alterado, nenhum @Ignore, guarda e workflows intactos.')
        print('    (Acrescentar testes/ficheiros novos é permitido e não é sinalizado.)')
        return 0

    for nivel, msg in violations:
        print(f'   [{nivel}] {msg}')
    print()
    if aprovado:
        hard = [m for n, m in violations if n == 'VIOLACAO_SEM_LABEL']
        if hard:
            print(f'GUARDA: FALHOU — a label "{APPROVAL_LABEL}" NÃO cobre @Ignore em testes ({len(hard)} caso(s)).')
            print('        Remova o @Ignore (ou transforme-o em verificação explícita aprovada pelo proprietário).')
            return 1
        print(f'GUARDA: PASSOU COM AVISOS — label "{APPROVAL_LABEL}" aplicada pelo proprietário.')
        print(f'        {apagados_testes} teste(s) apagado(s), {linhas_testes_removidas} linha(s) de teste removida(s), '
              f'{guard_tamper} alteração(ões) à guarda/workflows — listadas acima; aprovação registada no PR.')
        return 0

    print(f'GUARDA: FALHOU — {apagados_testes} teste(s) apagado(s), '
          f'{linhas_testes_removidas} linha(s) de teste removida(s), {ignore_adds} @Ignore, '
          f'{guard_tamper} alteração(ões) à guarda/workflows.')
    print()
    print('Regras: (1) testes existentes e limiares são intocáveis; (2) acrescentar testes é permitido;')
    print('(3) uma alteração justificada exige aprovação do proprietário — label "guarda-aprovada"')
    print('    no PR, aplicada SÓ depois de ler o diff acima. O @Ignore em testes nunca passa por label.')
    return 1


if __name__ == '__main__':
    raise SystemExit(main())
