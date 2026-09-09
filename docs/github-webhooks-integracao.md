# Integração com Webhooks do GitHub

Este documento explica, de forma geral e didática, **como funcionam os webhooks do GitHub**, **como configurá-los** e **quais tipos de payload o GitHub envia**. A ideia é servir como referência tanto para quem nunca mexeu com webhooks quanto para quem vai integrar qualquer sistema (não só este projeto) com eventos do GitHub.

No final, há uma seção mostrando **como este projeto especificamente usa webhooks** como exemplo prático de tudo que foi explicado.

---

## 1. O que é um webhook

Um webhook é uma forma de o GitHub **avisar automaticamente o seu sistema** quando algo acontece em um repositório — um push, a abertura de uma Pull Request, um novo release, etc. — sem que seu sistema precise ficar perguntando "mudou alguma coisa?" de tempos em tempos (o que seria *polling*).

Funciona assim: você cadastra uma URL do seu sistema no GitHub. Sempre que o evento configurado acontece, o GitHub faz uma requisição **HTTP POST** para essa URL, com os detalhes do evento no corpo da requisição (em JSON).

```mermaid
sequenceDiagram
    participant Dev as Desenvolvedor
    participant GH as GitHub
    participant App as Sua aplicação (endpoint de webhook)

    Dev->>GH: git push / abre PR / cria release...
    GH->>GH: Evento acontece no repositório
    GH->>App: POST /seu-endpoint (payload JSON + headers)
    App-->>GH: 200 OK (processado)
    Note over App: A aplicação processa o evento<br/>(idealmente de forma assíncrona)
```

Diferença chave em relação a uma API tradicional: **quem inicia a conversa é o GitHub**, não o seu sistema. Por isso sua aplicação precisa expor um endpoint público (acessível pela internet) para recebê-los.

---

## 2. Como configurar um webhook no GitHub

A configuração é feita na interface do GitHub, por repositório (ou por organização, se quiser aplicar a vários repositórios de uma vez):

1. No repositório, vá em **Settings → Webhooks → Add webhook**.
2. Preencha os campos:
   - **Payload URL**: a URL pública do seu endpoint (ex.: `https://seu-dominio.com/webhooks/github`).
   - **Content type**: `application/json` (recomendado) ou `application/x-www-form-urlencoded`.
   - **Secret**: uma chave secreta usada para assinar os payloads (explicado na seção 3 — **sempre configure isso**).
   - **SSL verification**: mantenha habilitado em produção.
3. Escolha **quais eventos** disparam o webhook:
   - *Just the push event* — só pushes.
   - *Send me everything* — todos os eventos (não recomendado, gera muito tráfego).
   - *Let me select individual events* — escolha granular (recomendado): `push`, `pull_request`, `issues`, `release`, etc.
4. Marque **Active** e salve.

Assim que salvo, o GitHub envia automaticamente um evento de teste (`ping`) para confirmar que o endpoint está acessível.

> O mesmo processo pode ser feito via API REST do GitHub (`POST /repos/{owner}/{repo}/hooks`), útil para automatizar a criação de webhooks em vários repositórios.

---

## 3. Segurança: validando a assinatura do payload

Como o endpoint de webhook é público, **qualquer pessoa poderia tentar enviar um POST falso** para ele, fingindo ser o GitHub. Para evitar isso, o GitHub assina cada payload usando o **Secret** configurado no passo anterior.

A cada requisição, o GitHub envia o header:

```
X-Hub-Signature-256: sha256=<assinatura HMAC>
```

Essa assinatura é o resultado de um **HMAC-SHA256** calculado sobre o corpo bruto (raw body) da requisição, usando o *Secret* como chave. Do lado do seu servidor, o processo de validação é:

```mermaid
flowchart LR
    A[Corpo bruto da requisição] --> B["Calcular HMAC-SHA256<br/>usando o Secret configurado"]
    B --> C{"Resultado é igual ao<br/>header X-Hub-Signature-256?"}
    C -->|Sim| D[✔ Payload autêntico<br/>processar evento]
    C -->|Não| E[✘ Rejeitar com 401<br/>não processar]
```

Pontos importantes:

- A comparação entre a assinatura calculada e a recebida deve usar uma função de **comparação em tempo constante** (ex.: `MessageDigest.isEqual` em Java), para evitar ataques de *timing attack*.
- É essencial usar o **corpo bruto (bytes originais)** da requisição para calcular o HMAC — se o corpo for reserializado por algum parser antes da validação, a assinatura não vai bater.
- Sem essa validação, qualquer requisição externa que "adivinhe" a URL do endpoint poderia disparar processamento indevido no seu sistema.

---

## 4. Anatomia de uma requisição de webhook

Toda entrega de webhook do GitHub inclui um conjunto de headers padrão, além do corpo JSON com os dados do evento:

| Header | Descrição |
|---|---|
| `X-GitHub-Event` | Nome do evento (`push`, `pull_request`, `issues`, etc.) — é o que diz **qual tipo de payload** está no corpo. |
| `X-GitHub-Delivery` | UUID único dessa entrega específica — útil para logs e para detectar reentregas duplicadas. |
| `X-Hub-Signature-256` | Assinatura HMAC-SHA256 do corpo (ver seção 3). |
| `Content-Type` | `application/json` (ou `application/x-www-form-urlencoded`, conforme configurado). |

O corpo (payload) sempre traz, no mínimo, informações sobre o **repositório** e o **remetente** (quem disparou a ação), além dos campos específicos daquele tipo de evento.

---

## 5. Tipos de evento e seus payloads

O GitHub tem dezenas de tipos de evento. Os mais usados em integrações de automação são:

### `ping`
Enviado uma única vez, automaticamente, quando o webhook é criado — serve só para confirmar que o endpoint está no ar. Não exige nenhum processamento além de responder `200 OK`.

### `push`
Disparado a cada `git push` para qualquer branch (inclusive tags e deleções de branch). É um dos eventos mais usados para automações como CI/CD ou reindexação de conteúdo.

Campos mais relevantes do payload:

```jsonc
{
  "ref": "refs/heads/main",              // branch (ou tag) que recebeu o push
  "before": "abc123...",                 // SHA antes do push
  "after": "def456...",                  // SHA depois do push (HEAD atual)
  "repository": { "full_name": "org/repo" },
  "pusher": { "name": "usuario" },
  "commits": [
    {
      "id": "def456...",
      "message": "mensagem do commit",
      "added": ["novo-arquivo.md"],      // arquivos criados nesse commit
      "modified": ["existente.md"],      // arquivos alterados
      "removed": []                      // arquivos removidos
    }
  ]
}
```

> Atenção: um único push pode conter **vários commits** de uma vez (ex.: `git push` depois de vários `git commit` locais, ou um merge). O array `commits` traz todos eles, então uma integração precisa iterar sobre a lista, não assumir só um commit.

### `pull_request`
Disparado em várias ações do ciclo de vida de uma PR, indicadas pelo campo `action`: `opened`, `edited`, `closed`, `reopened`, `synchronize` (novo push na branch da PR), entre outras.

```jsonc
{
  "action": "closed",
  "pull_request": {
    "number": 42,
    "merged": true,                       // só é true se a PR foi de fato mesclada
    "merge_commit_sha": "789ghi...",
    "base": { "ref": "main" },            // branch de destino
    "head": { "ref": "feature/x" }        // branch de origem
  },
  "repository": { "full_name": "org/repo" }
}
```

> Um erro comum é tratar `action == "closed"` como "PR mesclada" — uma PR também pode ser fechada **sem** merge. É preciso checar `pull_request.merged == true` separadamente.

### `issues`
Eventos do ciclo de vida de issues (`opened`, `closed`, `labeled`, `assigned`, etc.), com estrutura parecida com a de `pull_request`, trocando `pull_request` por `issue` no payload.

### `release`
Disparado quando um release é criado, publicado, editado ou removido (`action: published`, por exemplo) — útil para automações de deploy ou notificação.

### `workflow_run` / `check_run` / `check_suite`
Eventos relacionados à execução de GitHub Actions e checks — úteis para integrações que reagem ao resultado de pipelines de CI.

> A lista completa de eventos e seus payloads está sempre atualizada na documentação oficial do GitHub ("Webhook events and payloads"), que vale consultar como fonte de verdade para campos não cobertos aqui.

---

## 6. Entregas, reentregas e boas práticas

- **Timeout curto**: o GitHub espera a resposta do seu endpoint por poucos segundos. Se o processamento for demorado (ex.: baixar e indexar vários arquivos), o ideal é **responder rápido com 200 OK** e processar o evento de forma assíncrona/em background — nunca fazer o GitHub esperar o processamento completo.
- **Reentrega automática**: se o seu endpoint não responder (timeout) ou responder com erro, o GitHub tenta reentregar o payload algumas vezes. Isso significa que sua integração deve ser **idempotente** — processar o mesmo evento duas vezes não deve causar duplicação de dados.
- **Histórico de entregas**: a própria interface do GitHub (Settings → Webhooks → clique no webhook → aba "Recent Deliveries") mostra todas as entregas feitas, o payload enviado, a resposta recebida e permite **reenviar manualmente** uma entrega — muito útil para debugar.
- **Filtrar cedo**: como o mesmo endpoint costuma receber eventos de vários repositórios/branches (se o app estiver instalado em vários lugares), é comum validar logo no início se aquele evento é relevante (repositório certo, branch certa) antes de fazer qualquer trabalho pesado.
- **Nunca pular a validação de assinatura**: mesmo em ambiente de teste, é uma prática recomendada manter a validação sempre ativa.

---

## 7. Exemplo prático: como este projeto usa webhooks do GitHub

Este projeto usa webhooks para **manter a base de RAG atualizada automaticamente**: quando arquivos `.md` são adicionados em um repositório monitorado, eles são baixados, processados e indexados no vector store — sem precisar de reimportação manual.

```mermaid
flowchart TD
    A["GitHub: push ou merge de PR"] --> B["POST /webhooks/github<br/>(GitHubWebhookController)"]
    B --> C{"Header X-GitHub-Event"}
    C -->|push| D["handlePush"]
    C -->|pull_request| E["handlePullRequest"]
    C -->|ping| F["responde 'pong'"]
    C -->|outro| G["evento ignorado"]
    D --> H{"Assinatura HMAC válida?<br/>Branch configurada?"}
    E --> H
    H -->|não| I["401 / evento ignorado"]
    H -->|sim| J["Filtra arquivos .md<br/>adicionados na pasta configurada"]
    J --> K["Busca conteúdo de cada arquivo<br/>via API do GitHub"]
    K --> L["Faz parsing e divide em chunks"]
    L --> M["Indexa no vector store"]
    M --> N["Salva registro de auditoria"]
```

Principais decisões implementadas, mapeadas para os conceitos gerais explicados acima:

- **Endpoint único** (`POST /webhooks/github`, em `GitHubWebhookController`) para todos os eventos, roteando pelo header `X-GitHub-Event` — exatamente o padrão descrito na seção 4.
- **Validação HMAC-SHA256** do header `X-Hub-Signature-256` (`GitHubWebhookService.validateSignature`), usando comparação em tempo constante (`MessageDigest.isEqual`), como recomendado na seção 3.
- **Suporte aos eventos `push`, `pull_request` e `ping`** — os outros tipos de evento são simplesmente ignorados (respondendo `200 OK` para não gerar reentregas desnecessárias).
- **Configuração por repositório**, feita em `application.yaml` (`app.github.webhooks`), definindo qual repositório, branch, pasta e vector store de destino cada webhook alimenta — isso implementa o "filtrar cedo" da seção 6.
- **Processamento incremental**: no evento `push`, só os arquivos listados como `added` nos commits são processados (não o repositório inteiro); no evento `pull_request`, só os arquivos da PR mesclada com status `added`. Isso evita reprocessar/reindexar conteúdo que não mudou.
- **Filtro por tipo de arquivo e pasta**: apenas arquivos `.md` dentro do diretório configurado (`isEligibleFile`) são baixados e indexados.
- **Regra de negócio específica em `pull_request`**: só processa quando `action == "closed"` **e** `pull_request.merged == true` **e** a branch de destino (`base.ref`) bate com a configurada — evitando o erro comum citado na seção 5 de tratar "fechada" como sinônimo de "mesclada".
- **Auditoria**: cada ingestão disparada por webhook gera um registro (`DocumentImportRecord`) com repositório, ref, quantidade de arquivos e chunks processados — permitindo rastrear depois o que cada entrega de webhook indexou.

### Exemplo de configuração no projeto

```yaml
app:
  github:
    webhooks:
      - repo-url: https://github.com/tonyblack10/documentations
        directory: docs        # pasta monitorada dentro do repositório (opcional)
        branch: main
        store-id: redisVectorStore
        secret: ${GITHUB_WEBHOOK_SECRET:}
```

Isso corresponde exatamente ao passo 2 da seção 2 (Payload URL, eventos e Secret), só que a URL e os eventos (`push`, `pull_request`) são configurados manualmente na interface do GitHub, enquanto o *Secret*, o repositório, a branch e a pasta monitorada ficam do lado da aplicação.

---

## 8. Referências

- Documentação oficial do GitHub sobre webhooks: *"Webhooks documentation"* e *"Webhook events and payloads"* (github.com/en/developers/webhooks-and-events).
- Header de assinatura: *"Validating webhook deliveries"*.
