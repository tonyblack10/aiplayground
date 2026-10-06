# RAG no projeto: do início à RAG Agêntica — um comparativo

Este documento compara **como o fluxo de RAG funcionava no início do projeto** com **o estado atual, baseado em RAG Agêntica**. O objetivo é deixar claro, de forma didática:

- o que mudou em cada ponto de entrada (chat, painel de busca e ferramenta MCP);
- **por que** cada mudança foi feita;
- as **vantagens** e — com a mesma honestidade — as **desvantagens** e os riscos da nova abordagem;
- quando a abordagem antiga ainda faz sentido, e como voltar a ela por configuração.

> Documentos relacionados:
> - [`rag-agentica-melhorias.md`](rag-agentica-melhorias.md) — visão resumida e não técnica da mudança.
> - [`rag-agentica-tecnicas-e-parametros.md`](rag-agentica-tecnicas-e-parametros.md) — referência detalhada de cada técnica e de cada parâmetro.

---

## Sumário

1. [Resumo em 30 segundos](#1-resumo-em-30-segundos)
2. [Linha do tempo da evolução](#2-linha-do-tempo-da-evolução)
3. [Como funcionava no início](#3-como-funcionava-no-início)
4. [Como funciona hoje](#4-como-funciona-hoje)
5. [Comparação lado a lado](#5-comparação-lado-a-lado)
6. [Uma mesma pergunta, nos dois mundos](#6-uma-mesma-pergunta-nos-dois-mundos)
7. [Vantagens da RAG Agêntica](#7-vantagens-da-rag-agêntica)
8. [Desvantagens e riscos](#8-desvantagens-e-riscos)
9. [Custo e latência em números](#9-custo-e-latência-em-números)
10. [Quando a abordagem antiga ainda é a melhor escolha](#10-quando-a-abordagem-antiga-ainda-é-a-melhor-escolha)
11. [Conclusão](#11-conclusão)

---

## 1. Resumo em 30 segundos

| | **Início do projeto** | **Hoje (RAG Agêntica)** |
|---|---|---|
| **Ideia central** | Pegar a pergunta como veio, buscar os vetores mais parecidos e entregar. | Preparar a pergunta, buscar de forma mais ampla, depois **limpar e julgar** o que foi encontrado. |
| **Etapas** | 1 (busca vetorial) | Até 7 (reescrita, expansão, busca, junção, deduplicação, rerank, corte) |
| **Uso de LLM na busca** | Nenhum | 0 a 3 chamadas a um modelo auxiliar pequeno, conforme configuração |
| **Implementação** | Código diferente em cada ponto de entrada | Um único pipeline compartilhado (`AgenticRetrievalPipeline`) |
| **Configuração** | Praticamente nenhuma | ~25 propriedades em `app.rag.agentic.*` |
| **Resumo** | Simples, barato, rápido, frágil | Mais robusto e preciso, mais caro e mais complexo |

---

## 2. Linha do tempo da evolução

```mermaid
timeline
    title Evolução da recuperação de documentos (RAG)
    Início do projeto : RAG "ingênuo"
                      : Chat com QuestionAnswerAdvisor
                      : Busca vetorial direta no painel e no MCP
    Commit 8446526 : Pipeline agêntico compartilhado
                   : Rewrite, Multi-Query, Dedup, Rerank
                   : Chat passa a aceitar topK, limiar e filtro
    Commit 56806a5 : Perfil MCP adaptativo
                   : Portão de confiança, chamadas LLM fundidas
                   : Trimming da resposta e cache
    Commit 07e58e4 : Cache MCP no Redis da aplicação
                   : Invalidação por store
    Commits dd3a926 a cc2c01a : Filtros validados por store
                              : ValidatedFilter e SearchFilter estruturado
                              : Ferramenta describeRagFilterSchema
```

---

## 3. Como funcionava no início

No início, havia **três caminhos independentes** até o vector store, cada um com sua própria lógica, todos fazendo essencialmente a mesma coisa: **uma única busca por similaridade com o texto exato recebido**.

```mermaid
flowchart TD
    subgraph Chat["💬 Chat"]
        C1["Mensagem do usuário"] --> C2["QuestionAnswerAdvisor<br/>(Spring AI)"]
        C2 --> C3["similaritySearch<br/>topK = 4 · limiar = 0.0<br/>sem filtro"]
    end

    subgraph Admin["🔍 Painel de busca"]
        A1["Consulta + topK + limiar<br/>+ filtro em texto livre"] --> A2["DocumentManagementService<br/>.semanticSearch()"]
        A2 --> A3["store.similaritySearch(...)"]
    end

    subgraph MCP["🤖 Ferramenta MCP searchRagDocuments"]
        M1["Consulta do agente<br/>limiar padrão = 0.0"] --> M2["semanticSearch()"]
        M2 --> M3["Devolve conteúdo<br/>e metadados COMPLETOS"]
    end

    C3 --> VS[("Vector Store")]
    A3 --> VS
    M2 --> VS
```

### 3.1 No chat

O `ChatService` simplesmente anexava o advisor pronto do Spring AI:

```java
// Início do projeto
advisors.add(QuestionAnswerAdvisor.builder(vectorStoreRegistry.getStore(storeId)).build());
```

Isso significava:

- **`topK` fixo em 4** e **limiar `0.0`** (aceita qualquer resultado, por pior que seja) — os padrões do `SearchRequest`.
- O usuário **não podia** ajustar `topK`, limiar nem filtro pelo chat.
- A busca usava a **mensagem literal** do usuário, incluindo saudações, rodeios e erros de digitação.
- Os 4 trechos encontrados iam **direto para o prompt**, sem nenhuma verificação de relevância ou de duplicidade.

### 3.2 No painel de busca e na ferramenta MCP

```java
// Início do projeto
SearchRequest.Builder builder = SearchRequest.builder()
    .query(query).topK(topK).similarityThreshold(similarityThreshold);
if (filterExpression != null && !filterExpression.isBlank()) {
  builder.filterExpression(filterExpression);   // string livre, sem validação própria
}
return store.similaritySearch(builder.build());
```

- **Filtro como texto livre** (`source == 'readme.md'`), repassado sem validação do lado da aplicação, sem limite de tamanho e sem saber se o store de destino suporta aquele campo (no Redis, por exemplo, só campos indexados funcionam).
- No MCP, o **limiar padrão era `0.0`** e a resposta trazia **todo o conteúdo e todos os metadados** de cada chunk — o agente chamador pagava em tokens por tudo isso.
- Nenhum cache: o mesmo agente perguntando a mesma coisa duas vezes no mesmo loop pagava a busca duas vezes.

### 3.3 Pontos fortes da versão inicial

Vale reconhecer: a versão inicial **não era ruim**. Ela era:

- **Simples** — poucas linhas, fácil de entender e de depurar.
- **Rápida** — uma chamada de embedding + uma consulta ao store.
- **Barata** — nenhuma chamada extra de LLM.
- **Previsível** — o resultado dependia apenas do embedding e do store.

O problema é que essa simplicidade **transfere todo o trabalho para a qualidade da pergunta** — e, em uso real, perguntas raramente chegam bem formuladas.

---

## 4. Como funciona hoje

Hoje existe **um único orquestrador**, o `AgenticRetrievalPipeline`, usado pelos três pontos de entrada. Ele transforma a busca de uma etapa em um **pipeline de várias etapas**, cada uma configurável.

```mermaid
flowchart TD
    subgraph Entradas
        CHAT["💬 Chat"]
        ADMIN["🔍 Painel"]
        MCP["🤖 MCP"]
    end

    CHAT -->|"RetrievalAugmentationAdvisor"| PIPE
    ADMIN -->|"perfil DEFAULT"| PIPE
    MCP -->|"perfil MCP<br/>(cache + portão adaptativo)"| PIPE

    subgraph PIPE["⚙️ AgenticRetrievalPipeline"]
        direction TB
        F["Filtro validado<br/>por store"] --> RW
        RW["① Reescrita da consulta"] --> MQ["② Expansão multi-query<br/>(opcional)"]
        MQ --> VR["③ Busca vetorial<br/>por consulta"]
        VR --> J["④ Junção + ordenação"]
        J --> D["⑤ Deduplicação<br/>por conteúdo"]
        D --> R["⑥ Rerank por LLM<br/>(opcional)"]
        R --> K["⑦ Corte em topK"]
    end

    PIPE <--> VS[("Vector Store")]
    PIPE <-.-> AUX["🧠 LLM auxiliar<br/>gpt-4.1-nano · temp 0"]
    PIPE <-.-> REDIS[("Redis<br/>cache MCP")]
```

Em resumo, as novidades são:

| Novidade | O que faz |
|---|---|
| **Reescrita da consulta** | Um LLM pequeno transforma a pergunta em uma consulta clara e específica. |
| **Expansão multi-query** | Gera variações da pergunta para buscar por vários ângulos. |
| **Junção** | Une resultados de várias buscas, remove ids repetidos e ordena por score. |
| **Deduplicação por conteúdo** | Remove cópias do mesmo texto com ids diferentes. |
| **Rerank por LLM** | Um LLM pontua a relevância de cada trecho e descarta os fracos. |
| **Corte em topK** | Garante o tamanho final pedido, escolhido entre candidatos melhores. |
| **Contexto vazio controlado** | No chat, se nada relevante for encontrado, o modelo avisa em vez de responder sem base. |
| **Perfil MCP adaptativo** | Só usa LLM na busca quando a busca simples não parece confiável. |
| **Cache Redis (MCP)** | Consultas repetidas não custam nada; invalidado ao alterar documentos. |
| **Trimming da resposta (MCP)** | Limita conteúdo e metadados para economizar tokens do agente. |
| **Filtros validados** | Filtros são checados contra as capacidades de cada store; o MCP recebe um filtro estruturado e pode consultar o schema. |
| **Métricas** | `rag.agentic.stage` e `rag.agentic.cache` mostram o que rodou, o que foi pulado e a taxa de cache. |

---

## 5. Comparação lado a lado

### 5.1 Por ponto de entrada

| Aspecto | Início | Hoje |
|---|---|---|
| **Chat — busca** | `QuestionAnswerAdvisor`, mensagem literal | Pipeline agêntico via `RetrievalAugmentationAdvisor` |
| **Chat — topK / limiar / filtro** | Fixos (4 / 0.0 / nenhum) | Configuráveis na UI |
| **Chat — sem contexto relevante** | Comportamento padrão do advisor | Controlado por `empty-context.allow-empty` |
| **Painel — busca** | `similaritySearch` direto | Pipeline agêntico (perfil DEFAULT) |
| **MCP — busca** | `similaritySearch` direto | Pipeline com portão adaptativo (perfil MCP) |
| **MCP — limiar padrão** | `0.0` (aceita tudo) | `0.5` (configurável) |
| **MCP — resposta** | Conteúdo e metadados completos | Truncada a orçamento configurável |
| **MCP — consultas repetidas** | Recalculadas sempre | Cache Redis com TTL e invalidação |
| **Filtros** | String livre, sem validação própria | Validados por store; JSON estruturado + schema no MCP |

### 5.2 Por dimensão de qualidade

| Dimensão | Início | Hoje | Técnica responsável |
|---|:---:|:---:|---|
| Tolerância a perguntas mal formuladas | 🔴 Baixa | 🟢 Alta | Reescrita |
| Cobertura (recall) | 🟡 Média | 🟢 Alta | Reescrita + multi-query |
| Ausência de ruído (precisão) | 🔴 Baixa | 🟢 Alta | Limiar + dedup + rerank |
| Diversidade dos resultados | 🔴 Baixa (duplicatas) | 🟢 Alta | Junção + dedup |
| Proteção contra alucinação | 🟡 Média | 🟢 Alta | Rerank + contexto vazio |
| Consistência entre chat, painel e MCP | 🔴 Cada um diferente | 🟢 Idêntica | Pipeline único |
| Segurança dos filtros | 🟡 Média | 🟢 Alta | `ValidatedFilter` / `ConditionFilter` |

### 5.3 Por dimensão operacional

| Dimensão | Início | Hoje |
|---|:---:|:---:|
| Latência por busca | 🟢 Mínima | 🟡 Maior (depende da configuração) |
| Custo por busca | 🟢 Só embedding | 🟡 Embedding + 0 a 3 chamadas LLM |
| Complexidade do código | 🟢 Baixa | 🔴 Alta |
| Quantidade de configuração | 🟢 Quase nenhuma | 🔴 ~25 propriedades |
| Dependências externas na busca | 🟢 Embedding + store | 🟡 + LLM auxiliar + Redis (cache) |
| Previsibilidade/determinismo | 🟢 Alta | 🟡 Boa (temperatura 0), mas depende do LLM |
| Observabilidade | 🔴 Apenas logs | 🟢 Métricas por etapa e logs detalhados |

---

## 6. Uma mesma pergunta, nos dois mundos

Cenário: a base contém a documentação do projeto. O `README.md` foi importado **duas vezes** (via GitHub e via upload). O usuário pergunta no chat:

> **"oi! queria saber quanto tempo dura aquele token de login, sabe?"**

### 6.1 No início

```mermaid
sequenceDiagram
    actor U as Usuário
    participant QA as QuestionAnswerAdvisor
    participant VS as Vector Store
    participant LLM as LLM principal

    U->>QA: "oi! queria saber quanto tempo dura aquele token de login, sabe?"
    QA->>VS: busca com a frase literal (topK=4, limiar=0.0)
    VS-->>QA: 4 trechos
    Note over QA: 1. "Login com usuário e senha..." (0.71)<br/>2. "Tokens JWT têm header, payload..." (0.69)<br/>3. "Tokens JWT têm header, payload..." (0.69) ← cópia<br/>4. "Como fazer login no painel..." (0.66)
    QA->>LLM: pergunta + 4 trechos
    LLM-->>U: Resposta genérica sobre login e JWT,<br/>sem o tempo de expiração
```

O que deu errado:

- A frase coloquial "puxou" a busca para **"login"**, não para **"expiração do token"**.
- Uma **cópia** do mesmo trecho ocupou 1 dos 4 lugares.
- O trecho com `app.jwt.expiration-ms` (a resposta certa) **ficou em 5º** e nunca chegou ao prompt.
- O LLM respondeu com o que tinha — algo vago, ou pior, um palpite.

### 6.2 Hoje (rewrite + multi-query + dedup + rerank ligados)

```mermaid
sequenceDiagram
    actor U as Usuário
    participant P as Pipeline agêntico
    participant AUX as LLM auxiliar
    participant VS as Vector Store
    participant LLM as LLM principal

    U->>P: "oi! queria saber quanto tempo dura aquele token de login, sabe?"
    P->>AUX: reescrever
    AUX-->>P: "Tempo de expiração do token JWT"
    P->>AUX: gerar variações
    AUX-->>P: "Configuração de validade do JWT",<br/>"Propriedade expiration-ms do token",<br/>"Duração da sessão autenticada"
    par 4 buscas
        P->>VS: consulta 1
        P->>VS: consulta 2
        P->>VS: consulta 3
        P->>VS: consulta 4
    end
    VS-->>P: 11 trechos distintos (após junção)
    Note over P: Dedup: remove a cópia do README → 10
    P->>AUX: pontuar relevância dos 10
    AUX-->>P: notas
    Note over P: Rerank: mantém 3 com nota ≥ 0.5<br/>1º "app.jwt.expiration-ms ... 86400000 (24h)" (0.95)
    P->>LLM: pergunta + 3 trechos relevantes
    LLM-->>U: "O token expira em 24 horas<br/>(app.jwt.expiration-ms = 86400000)."
```

O que melhorou:

- A **reescrita** removeu o ruído e focou no conceito certo.
- As **variações** encontraram o trecho com o nome da propriedade.
- O **dedup** liberou o lugar ocupado pela cópia.
- O **rerank** colocou no topo o trecho que **responde** à pergunta, e descartou os que só "falavam do assunto".

O preço: **3 chamadas extras ao LLM auxiliar** e **4 buscas** em vez de 1. É exatamente esse equilíbrio que as próximas seções discutem.

---

## 7. Vantagens da RAG Agêntica

### 7.1 Respostas mais corretas e mais bem fundamentadas

É o ganho principal. A combinação de técnicas ataca as duas causas de respostas ruins em RAG:

```mermaid
flowchart LR
    subgraph Causas["Por que o RAG responde mal"]
        A["A resposta existe,<br/>mas não foi encontrada<br/>(recall baixo)"]
        B["Veio muita coisa<br/>irrelevante junto<br/>(precisão baixa)"]
    end
    subgraph Solucoes["O que a RAG Agêntica faz"]
        A1["Reescrita<br/>Multi-query"]
        B1["Limiar<br/>Dedup<br/>Rerank"]
    end
    A --> A1
    B --> B1
```

### 7.2 Robustez contra a forma como as pessoas perguntam

Usuários escrevem com saudações, gírias, abreviações, erros e falta de contexto. Antes, isso afetava diretamente a busca. Agora, a reescrita normaliza a pergunta **antes** de virar embedding.

### 7.3 Menos espaço desperdiçado no contexto

Duplicatas (mesmo documento importado de duas fontes, sobreposição de chunks) eram comuns e silenciosas. Agora, junção e dedup garantem que **cada slot do topK traz informação nova**.

### 7.4 Menos alucinação

Dois mecanismos reduzem respostas "inventadas":

- o **rerank** remove trechos que parecem relevantes mas não respondem à pergunta, evitando que o LLM "costure" uma resposta com material errado;
- com `empty-context.allow-empty: false`, quando nada relevante sobra, o chat **diz que não encontrou** em vez de responder sem base.

### 7.5 Mesma qualidade em todos os pontos de entrada

Antes, o chat usava um advisor, o painel e o MCP usavam outra lógica. Um resultado que aparecia no painel podia não aparecer no chat. Hoje, **os três usam o mesmo pipeline**: o que você testa no painel de busca é o que o chat e os agentes recebem.

### 7.6 Tudo é configurável — inclusive desligável

Cada etapa tem seu `enabled`. É possível equilibrar qualidade e custo **por ambiente**, sem mudar código. No limite, desligando tudo, o comportamento se aproxima do original.

### 7.7 Pensada para agentes (MCP)

O perfil MCP reconhece que quem chama é outro LLM, que pode chamar a ferramenta muitas vezes:

- **Portão adaptativo:** consultas já boas custam **zero** chamadas extras de LLM;
- **Chamada fundida:** reescrita + expansão em **uma** chamada só;
- **Buscas em paralelo** (virtual threads);
- **Cache Redis:** repetições custam **zero**, e o cache é invalidado quando os documentos mudam;
- **Trimming:** resposta compacta, protegendo a janela de contexto do agente;
- **Limiar padrão 0.5** em vez de 0.0: o agente não recebe lixo por padrão.

### 7.8 Filtros mais seguros e mais úteis

Filtros agora são **validados** contra as capacidades de cada store (chaves, tipos, operadores, limites de tamanho). Agentes podem chamar `describeRagFilterSchema` para descobrir quais campos podem filtrar, em vez de tentar e errar.

### 7.9 Degradação graciosa

Toda etapa opcional **falha aberto**: se o LLM auxiliar ou o Redis falharem, a busca continua com o resultado da etapa anterior. **No pior caso, o resultado é equivalente ao RAG simples**, não um erro.

### 7.10 Observabilidade

Métricas `rag.agentic.stage` (por etapa, rodou/pulou) e `rag.agentic.cache` (hit/miss), somadas ao `gen_ai.client.token.usage` do Spring AI, permitem **medir** o custo e o efeito de cada configuração — algo impossível na versão inicial.

---

## 8. Desvantagens e riscos

Nenhuma dessas desvantagens invalida a mudança, mas todas devem ser conhecidas por quem opera ou evolui o sistema.

### 8.1 Mais latência

Cada etapa com LLM adiciona uma ida e volta à API (tipicamente centenas de milissegundos). No chat, isso aparece como **mais tempo até o primeiro token** da resposta.

```mermaid
gantt
    title Tempo até iniciar a resposta no chat (ilustrativo)
    dateFormat X
    axisFormat %L ms
    section Início
    Busca vetorial            :0, 150
    section Hoje (padrão: rewrite)
    Reescrita (LLM)           :0, 400
    Busca vetorial            :400, 550
    section Hoje (tudo ligado)
    Reescrita (LLM)           :0, 400
    Multi-query (LLM)         :400, 900
    4 buscas (sequenciais)    :900, 1500
    Rerank (LLM)              :1500, 2300
```

> Os tempos acima são **ilustrativos**; os reais dependem do modelo, da rede e do store. Use as métricas para medir no seu ambiente.

### 8.2 Mais custo

Cada busca passa a consumir tokens do modelo auxiliar — e o rerank envia **trechos dos documentos** no prompt. Em volume alto (por exemplo, um agente chamando o MCP dezenas de vezes por tarefa), o custo cresce rápido. Por isso multi-query e rerank vêm **desligados por padrão**.

### 8.3 Muito mais complexidade

| | Início | Hoje |
|---|---|---|
| Classes envolvidas na busca | ~2 | ~15 (pipeline, config, properties, post-processors, expander, cache, filtros...) |
| Propriedades de configuração | 0 | ~25 |
| Caminhos de execução | 1 | Vários (perfis × flags × portão adaptativo × cache) |

Consequências práticas:

- **Mais difícil de depurar:** "por que este documento não apareceu?" pode ter resposta em qualquer uma das etapas (reescrita mudou o sentido? dedup removeu? rerank descartou? cortou no topK?). Os logs em `DEBUG` ajudam, mas exigem leitura cuidadosa.
- **Mais difícil de testar:** é preciso testar combinações de flags e simular respostas do LLM.
- **Curva de aprendizado:** quem chega ao projeto precisa entender várias técnicas antes de mexer com segurança.

### 8.4 Dependência de um LLM no caminho da busca

A qualidade da busca agora depende também do comportamento de um segundo modelo:

- **Reescrita pode distorcer o sentido.** Uma pergunta com um termo muito específico (um código de erro, um nome interno) pode ser "generalizada" pelo LLM e perder precisão. Isso é parcialmente mitigado no MCP, cuja busca base sempre usa a consulta original — mas, no chat e no painel, **só a consulta reescrita é buscada**.
- **Rerank pode errar.** O LLM lê apenas os primeiros `max-content-chars` (500) de cada trecho; se a resposta estiver no final do chunk, ele pode dar nota baixa e **descartar o trecho certo**. Se o `rerank-max-tokens` for insuficiente para pontuar todos os candidatos, os não pontuados também são descartados.
- **Troca de modelo muda o comportamento.** Atualizar `auxiliary.model` pode alterar reescritas e notas, exigindo revalidar a qualidade.
- **Os prompts internos estão em inglês**, enquanto boa parte dos documentos e perguntas é em português; isso funciona bem com modelos atuais, mas é um ponto de atenção ao trocar para modelos menores.

### 8.5 Limiares absolutos são frágeis

Valores como `confident-score: 0.75` e `default-similarity-threshold: 0.5` assumem uma escala de score. Essa escala **varia entre modelos de embedding e entre stores** (Simple, pgvector e Redis calculam distância/similaridade de formas diferentes). Um valor bom em um store pode ser rígido demais em outro — exigindo calibração por ambiente.

### 8.6 Pequenas inconsistências entre os pontos de entrada

O pipeline é compartilhado, mas há diferenças sutis:

- No **chat**, o pipeline roda dentro do `RetrievalAugmentationAdvisor` do Spring AI, que **não aplica o corte final em topK**. Com multi-query ligado, o chat pode receber mais trechos do que o `topK` configurado (mais tokens no prompt principal).
- `multi-query.enabled`, `rerank.enabled` e `query-rewrite.enabled` são **globais**: ligar multi-query para o MCP também liga para o chat e o painel.
- A busca do **painel** executa as consultas expandidas em sequência; só o perfil **MCP** usa paralelismo.

### 8.7 Novas dependências operacionais

- O cache MCP depende do **Redis** (que falha aberto, mas sem Redis não há economia).
- A invalidação do cache usa o comando `KEYS` com padrão, que é O(N) no Redis; com muitas chaves e importações frequentes, pode pesar.
- O conteúdo dos documentos passa a ser enviado **também ao modelo auxiliar** durante o rerank — relevante se houver requisitos de privacidade sobre quais dados vão para a API externa (embora, no chat, esses trechos já fossem enviados ao modelo principal).

### 8.8 Limitação que **não** foi resolvida

Tanto antes quanto agora, a busca usa **apenas a mensagem atual**, sem o histórico da conversa. Uma pergunta de acompanhamento como *"e no Redis?"* continua sendo buscada sem saber do que se falava antes. A reescrita ajuda a limpar a pergunta, mas não traz contexto que ela não tem. (O Spring AI oferece um `CompressionQueryTransformer` para esse caso, ainda não utilizado no projeto.)

### 8.9 Resumo: vantagens × desvantagens

```mermaid
mindmap
  root((RAG Agêntica))
    Vantagens
      Maior recall
        Reescrita
        Multi-query
      Maior precisão
        Dedup
        Rerank
        Limiar no MCP
      Menos alucinação
        Contexto vazio controlado
      Consistência
        Pipeline único
      Eficiente para agentes
        Portão adaptativo
        Cache Redis
        Trimming
      Filtros validados
      Observabilidade
      Falha aberto
    Desvantagens
      Mais latência
      Mais custo por busca
      Mais complexidade
        Depuração
        Testes
        Configuração
      Dependência de LLM auxiliar
        Reescrita pode distorcer
        Rerank pode descartar o certo
      Limiares sensíveis ao store
      Diferenças sutis entre entradas
      Dependência do Redis
```

---

## 9. Custo e latência em números

Os números abaixo **não são estimativas**: são contados diretamente do código, por busca. "Busca vetorial" = 1 chamada de embedding + 1 consulta ao store.

| Cenário | Chamadas ao LLM auxiliar | Buscas vetoriais |
|---|:---:|:---:|
| **Início do projeto** (qualquer ponto de entrada) | **0** | **1** |
| Hoje — tudo desligado | 0 | 1 |
| Hoje — padrão (só reescrita) | 1 | 1 |
| Hoje — reescrita + rerank | 2 | 1 |
| Hoje — reescrita + multi-query (`count: 3`) | 2 | 4 |
| Hoje — tudo ligado | 3 | 4 |
| Hoje — MCP, cache hit | **0** | **0** |
| Hoje — MCP, busca base confiante | 0 | 1 |
| Hoje — MCP, não confiante, só reescrita | 1 | 2 |
| Hoje — MCP, não confiante, reescrita + multi-query fundidas | 1 | 5 (em paralelo) |

```mermaid
xychart-beta
    title "Chamadas ao LLM auxiliar por busca"
    x-axis ["Início", "Padrão", "Rewrite+Rerank", "Rewrite+MQ", "Tudo ligado", "MCP cache", "MCP confiante", "MCP escalado"]
    y-axis "Chamadas LLM" 0 --> 4
    bar [0, 1, 2, 2, 3, 0, 0, 1]
```

Observe que o **perfil MCP** pode ser **mais barato que o início do projeto** em uso repetido: com o cache, uma consulta repetida não faz nem a busca vetorial que a versão inicial sempre fazia.

---

## 10. Quando a abordagem antiga ainda é a melhor escolha

A RAG Agêntica não é sempre a resposta certa. A busca simples continua adequada quando:

| Situação | Por quê |
|---|---|
| Base pequena e homogênea (poucos documentos, mesmo assunto) | Quase qualquer busca encontra o trecho certo; as etapas extras não agregam. |
| Consultas geradas por sistemas, já bem formuladas | Reescrever é desperdício (o portão adaptativo do MCP já trata isso). |
| Buscas por termos exatos (códigos, ids, nomes de propriedade) | A reescrita pode generalizar o termo; um filtro de metadados ou busca exata seria melhor. |
| Latência crítica (autocomplete, busca "ao digitar") | Cada chamada ao LLM é perceptível. |
| Testes de carga, demonstrações sem orçamento de API | O custo extra não se justifica. |

### Como "voltar" ao comportamento antigo por configuração

```yaml
app.rag.agentic:
  query-rewrite: { enabled: false }
  multi-query:   { enabled: false }
  dedup:         { enabled: true }    # gratuito e só ajuda; pode manter
  rerank:        { enabled: false }
```

Com isso, o pipeline faz **uma busca vetorial** por consulta, como no início — mas mantendo os ganhos que não custam nada: deduplicação, filtros validados, pipeline único, trimming e cache no MCP, e métricas.

---

## 11. Conclusão

```mermaid
flowchart LR
    A["🔎 Início<br/>Busca direta<br/><br/>✅ simples, rápida, barata<br/>❌ frágil, ruidosa,<br/>inconsistente"] ==>|"evolução"| B["🧠 Hoje<br/>RAG Agêntica<br/><br/>✅ precisa, robusta,<br/>consistente, observável<br/>⚠️ mais cara, mais lenta,<br/>mais complexa"]
```

A mudança trocou **simplicidade** por **qualidade e controle**:

- A versão inicial delegava toda a qualidade à pergunta do usuário. Funcionava bem em casos fáceis e falhava silenciosamente nos difíceis.
- A versão atual **trabalha a pergunta antes** e **avalia os resultados depois**, com um pipeline único para chat, painel e agentes, e com cada etapa podendo ser ligada, desligada e medida.
- Os custos — latência, tokens, complexidade e dependência de um LLM auxiliar — são reais, mas **controláveis**: o padrão liga só a etapa de melhor custo-benefício (reescrita), deixa as caras (multi-query e rerank) como opção, e o perfil MCP gasta apenas quando necessário.

A recomendação prática é: **comece pela configuração padrão, meça com as métricas e ligue as técnicas mais caras apenas onde a qualidade medida justificar.**
