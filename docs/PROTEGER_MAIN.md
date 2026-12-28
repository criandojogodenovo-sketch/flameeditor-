# PROTEGER A MAIN — passo a passo (harness do flameeditor-)

Objectivo: **ninguma alteração entra na `main` sem pull request com CI
verde** (build + testes unitários + testes instrumentados + guarda), e
**nenhum teste/limiar existente é alterado ou apagado** sem aprovação
explícita do proprietário.

Este ficheiro documenta (1) o que já está activo no repositório, (2) os
passos de configuração no GitHub (web e API), (3) o fluxo de aprovação
de alterações justificadas, (4) como verificar que a protecção funciona.

---

## 1. O que já está activo (após o merge deste PR)

| Peça | Estado |
| --- | --- |
| CI em cada PR (build, unit, instrumentados) | workflow `android-m0a` — jobs `Build APK + unit tests` e `Instrumented tests (emulador KVM)`; corre em `push` na main e em **todos os pull requests** |
| Job **guarda** | job `guarda (testes e limiares intactos)` — `scripts/guard.py`; falha o PR se (1) um ficheiro de teste for apagado, (2) um ficheiro de teste perder linhas (limiares alterados contam-se como remoção), (3) aparecer `@Ignore` em linhas adicionadas, (4) `scripts/guard.py` ou `.github/workflows/` perderem linhas (desarmar a guarda por PR), (5) modo executável retirado a ficheiro protegido. **Acrescentar testes/ficheiros é permitido** (adições puras não são sinalizadas). |
| Aprovação de alteração justificada | label **`guarda-aprovada`** no PR, aplicada pelo proprietário — degrada 1/2/4/5 para AVISOS. `@Ignore` em ficheiros de teste **nunca** passa por label. |
| APK em cada run | artefacto `app-debug-apk` (30 dias) — instalar no telemóvel a partir da página da run. |

## 2. Passos para proteger a main no GitHub (web)

1. Abrir `https://github.com/criandojogodenovo-sketch/flameeditor-/settings/branches`.
2. Em «Branch protection rules» carregar **Add rule**.
3. Em «Branch name pattern» escrever `main`.
4. Marcar **Require a pull request before merging**.
   - (Opcional, se houver mais pessoas: **Require approvals** = 1.)
5. Marcar **Require status checks to pass before merging** e, na pesquisa,
   seleccionar **todos** os jobs:
   - `Build APK + unit tests`
   - `Instrumented tests (emulador KVM)`
   - `guarda (testes e limiares intactos)`
   - Marcar também **Require branches to be up to date before merging**
     (evita merges que nunca correram CI sobre o main actualizado).
6. Marcar **Do not allow bypassing the above settings** (aplica também ao
   proprietário — ninguém faz push directo nem merge com checks vermelhos).
7. Marcar **Restrict deletions** (ninguém apaga a main).
8. Deixar **desligado** «Allow force pushes».
9. **Create** / **Save changes**.

> O passo 5 é o que impede "desarmar a guarda por PR": se um PR apagar o
> job guarda do workflow, o check `guarda (…)` deixa de ser reportado e o
> PR fica **bloqueado por check em falta** — não por vermelho.

## 3. O mesmo pela API (equivalente programático)

```bash
TOKEN=ghp_…   # token com permissão de administração do repo
curl -X PUT \
  -H "Authorization: token $TOKEN" \
  -H "Accept: application/vnd.github+json" \
  https://api.github.com/repos/criandojogodenovo-sketch/flameeditor-/branches/main/protection \
  -d '{
    "required_status_checks": {
      "strict": true,
      "contexts": [
        "Build APK + unit tests",
        "Instrumented tests (emulador KVM)",
        "guarda (testes e limiares intactos)"
      ]
    },
    "enforce_admins": true,
    "required_pull_request_reviews": null,
    "restrictions": null,
    "allow_force_pushes": false,
    "allow_deletions": false
  }'
```

## 4. Fluxo de trabalho normal

1. `git checkout -b <branch> main` → trabalhar → `git push -u origin <branch>`.
2. Abrir PR contra `main`. A CI corre **os três jobs + guarda**.
3. **Guarda verde** + CI verde → merge (botão normal).
4. **Guarda vermelha** (alterou/apagou testes ou limiares):
   - o PR lista exactamente o que mexeu em testes;
   - se a alteração for justificada (ex.: reposição de limiares
     ordenada pelo proprietário, renome de ficheiro de teste), o
     **proprietário** aplica a label `guarda-aprovada` e o guarda passa
     a emitir apenas AVISOS (excepto `@Ignore` em testes — esse nunca
     passa e exige remoção ou decisão directa);
   - a label é aplicada em `https://github.com/…/pull/<n>/labels`.
   - **Nunca** aplicar a label sem ler o diff listado pelo guarda.
5. Nunca `git push origin main`. A regra 6/7 acima torna isso impossível
   mesmo para o proprietário.

## 5. Verificar que a protecção funciona (teste de fumo)

1. Criar um branch de teste com um PR que apague um teste qualquer
   (ex.: remover um `@Test` de `core/src/test/…`) → o job guarda tem de
   **falhar** com «TESTE alterado … linhas removidas».
2. Tentar `git push origin main` → o GitHub tem de **recusar**
   (`protected branch hook declined`).
3. Abrir um PR que acrescente um teste NOVO → o guarda tem de **passar**
   (adições são permitidas).
4. Abrir um PR que acrescente `@Ignore` a um teste → o guarda tem de
   **falhar** com `VIOLACAO_SEM_LABEL` (nem a label aprova).

## 6. Limitações conhecidas (honestidade)

- A guarda compara texto (linhas removidas/adicionadas), não semântica:
  um PR que **acrescente** código que enfraquece um teste sem apagar
  linhas (ex.: inserir `assumeTrue(false)` no início de um teste) NÃO é
  apanhado pela guarda. Os saltos `Assume` são, no entanto, visíveis nos
  relatórios da run («N tests skipped») e devem ser conferidos.
- A required check liga-se ao NOME do job; renomear o job guarda no
  workflow sem actualizar a branch protection desarma o requisito
  (o guarda vigia o workflow, mas a lista de checks tem de ser mantida
  à mão — ver passo 2.5).
- A label `guarda-aprovada` pode ser aplicada por qualquer colaborador
  com permissão de escrita; em repositório pessoal/solo o único com essa
  permissão é o proprietário.
