# RAG Agêntica: técnicas, parâmetros e como elas melhoram os resultados

Este documento é um **guia técnico e didático** sobre o pipeline de RAG Agêntica do projeto. Ele explica:

- **quais técnicas** são usadas em cada etapa da recuperação de documentos;
- **quais parâmetros** (`application.yaml`) controlam cada técnica;
- **como cada técnica**, isoladamente e **em conjunto**, melhora a qualidade do que é devolvido;
- **qual o custo** (chamadas de LLM, buscas vetoriais, latência) de cada escolha;
- **receitas de configuração** para cenários comuns.

> Para uma visão mais resumida de "antes vs. depois", veja também [`rag-agentica-melhorias.md`](rag-agentica-melhorias.md).

---

## Sumário

1. [Conceitos fundamentais](#1-conceitos-fundamentais)
2. [Visão geral da arquitetura](#2-visão-geral-da-arquitetura)
3. [As técnicas, uma a uma](#3-as-técnicas-uma-a-uma)
   - 3.1 [Busca vetorial com limiar de similaridade (base)](#31-busca-vetorial-com-limiar-de-similaridade-a-base)
   - 3.2 [Filtro de metadados](#32-filtro-de-metadados)
   - 3.3 [Reescrita da consulta (Query Rewrite)](#33-reescrita-da-consulta-query-rewrite)
   - 3.4 [Expansão em múltiplas consultas (Multi-Query)](#34-expansão-em-múltiplas-consultas-multi-query)
   - 3.5 [Junção dos resultados (Document Joiner)](#35-junção-dos-resultados-document-joiner)
   - 3.6 [Deduplicação por conteúdo](#36-deduplicação-por-conteúdo)
   - 3.7 [Reranqueamento por LLM (Rerank / Relevance Filter)](#37-reranqueamento-por-llm-rerank--relevance-filter)
   - 3.8 [Corte final em Top-K](#38-corte-final-em-top-k)
   - 3.9 [Tratamento de contexto vazio](#39-tratamento-de-contexto-vazio)
   - 3.10 [Modelo auxiliar dedicado](#310-modelo-auxiliar-dedicado)
4. [Perfis de recuperação: DEFAULT, Chat e MCP](#4-perfis-de-recuperação-default-chat-e-mcp)
5. [Técnicas exclusivas do perfil MCP](#5-técnicas-exclusivas-do-perfil-mcp)
   - 5.1 [Portão adaptativo (Adaptive Gate)](#51-portão-adaptativo-adaptive-gate)
   - 5.2 [Reescrita + expansão fundidas em uma única chamada](#52-reescrita--expansão-fundidas-em-uma-única-chamada)
   - 5.3 [Busca paralela com virtual threads](#53-busca-paralela-com-virtual-threads)
   - 5.4 [Cache de resultados no Redis](#54-cache-de-resultados-no-redis)
   - 5.5 [Orçamento de resposta (trimming)](#55-orçamento-de-resposta-trimming)
6. [Como as técnicas se combinam](#6-como-as-técnicas-se-combinam)
7. [Custo de cada configuração](#7-custo-de-cada-configuração)
8. [Resiliência: tudo "falha aberto"](#8-resiliência-tudo-falha-aberto)
9. [Observabilidade: métricas e logs](#9-observabilidade-métricas-e-logs)
10. [Receitas de configuração](#10-receitas-de-configuração)
11. [Referência completa de parâmetros](#11-referência-completa-de-parâmetros)
12. [Solução de problemas](#12-solução-de-problemas)
13. [Mapa do código](#13-mapa-do-código)

---

## 1. Conceitos fundamentais

Antes de entrar nas técnicas, vale alinhar o vocabulário. Todo o resto do documento usa esses termos.

### 1.1 RAG em uma frase

**RAG** (*Retrieval-Augmented Generation*) = antes de a IA responder, **buscamos trechos relevantes** nos documentos importados e os **colamos no prompt** como contexto. A qualidade da resposta depende diretamente da qualidade desses trechos.

### 1.2 Embeddings e similaridade

Cada trecho de documento (*chunk*) é convertido em um **vetor numérico** (*embedding*) que representa o seu "significado". A pergunta do usuário também é convertida em vetor. A busca vetorial encontra os chunks cujos vetores estão **mais próximos** do vetor da pergunta.

```mermaid
flowchart LR
    subgraph Ingestão
        D[Documento] --> S[Split em chunks<br/>TokenTextSplitter]
        S --> E1[Embedding de cada chunk]
        E1 --> VS[(Vector Store<br/>Simple / pgvector / Redis)]
    end
    subgraph Consulta
        Q[Pergunta] --> E2[Embedding da pergunta]
        E2 --> K{Vizinhos mais<br/>próximos}
        VS --> K
        K --> R[Chunks + score<br/>de similaridade]
    end
```

O **score de similaridade** vai de `0.0` (nada a ver) a `1.0` (idêntico).

### 1.3 Precisão vs. Revocação (Recall)

São as duas métricas que todas as técnicas tentam melhorar — e muitas vezes uma melhora às custas da outra:

| Métrica | Pergunta que ela responde | Problema quando está baixa |
|---|---|---|
| **Revocação (recall)** | "Dos trechos relevantes que existem na base, quantos eu encontrei?" | A resposta certa **existe** nos documentos, mas não chegou ao prompt. A IA responde "não sei" ou inventa. |
| **Precisão (precision)** | "Dos trechos que eu trouxe, quantos eram de fato relevantes?" | O prompt fica cheio de **ruído**. A IA se confunde, mistura assuntos, gasta tokens à toa. |

Uma forma visual de pensar:

```mermaid
flowchart LR
    subgraph Base["Base de documentos"]
        direction TB
        R1["✅ relevante"]
        R2["✅ relevante"]
        R3["✅ relevante"]
        N1["❌ irrelevante"]
        N2["❌ irrelevante"]
        N3["❌ irrelevante"]
    end
    subgraph Trazidos["Trazidos pela busca"]
        direction TB
        T1["✅ relevante"]
        T2["❌ irrelevante"]
    end
    R1 -.-> T1
    N1 -.-> T2
```

No exemplo acima: recall = 1/3 (achamos 1 dos 3 relevantes); precisão = 1/2 (metade do que trouxemos é útil).

**Regra prática que guia este documento:**

- Técnicas de **pré-recuperação** (reescrita, multi-query) tendem a **aumentar o recall**.
- Técnicas de **pós-recuperação** (deduplicação, rerank, limiar, top-K) tendem a **aumentar a precisão**.
- O pipeline agêntico combina as duas famílias: primeiro **abre a rede**, depois **filtra o que veio**.

### 1.4 Por que "agêntica"?

Porque algumas etapas usam um **LLM auxiliar** como um pequeno agente que **toma decisões sobre a busca**: reformula a pergunta, gera variações, julga a relevância dos resultados. No perfil MCP, o pipeline ainda **decide sozinho** se vale a pena gastar essas chamadas (portão adaptativo).

---

## 2. Visão geral da arquitetura

O orquestrador central é a classe `AgenticRetrievalPipeline`. Ela é **compartilhada** por três pontos de entrada, garantindo que todos tenham a mesma qualidade de recuperação:

```mermaid
flowchart TD
    subgraph Entradas
        CHAT["💬 Chat<br/>ChatService"]
        ADMIN["🔍 Painel de busca<br/>RagManagementController"]
        MCP["🤖 Ferramenta MCP<br/>searchRagDocuments"]
    end

    CHAT -->|"buildAdvisor()<br/>RetrievalAugmentationAdvisor"| P
    ADMIN -->|"retrieve(DEFAULT, ...)"| P
    MCP -->|"retrieve(MCP, ...)"| P

    P["⚙️ AgenticRetrievalPipeline"]

    P --> PRE["Pré-recuperação<br/>Rewrite · Multi-Query"]
    PRE --> RET["Recuperação<br/>Busca vetorial + filtro + limiar"]
    RET --> POST["Pós-recuperação<br/>Join · Dedup · Rerank · Top-K"]

    RET <--> VS[("Vector Stores<br/>simple · pgvector · redis")]
    PRE <-.-> AUX["🧠 LLM auxiliar<br/>gpt-4.1-nano, temp=0"]
    POST <-.-> AUX
    P <-.->|só perfil MCP| CACHE[("Redis<br/>cache de resultados")]
```

O pipeline completo, com todas as etapas ligadas, fica assim:

```mermaid
flowchart TD
    Q["Pergunta original"] --> RW["① Query Rewrite<br/><i>app.rag.agentic.query-rewrite</i>"]
    RW --> MQ{"② Multi-Query?<br/><i>app.rag.agentic.multi-query</i>"}
    MQ -->|desligado| ONE["1 consulta"]
    MQ -->|ligado| MANY["N+1 consultas"]
    ONE --> VR
    MANY --> VR
    VR["③ Busca vetorial por consulta<br/>topK · similarityThreshold · filtro"]
    VR --> J["④ Join<br/>une, remove ids repetidos,<br/>ordena por score"]
    J --> DD["⑤ Dedup por conteúdo<br/><i>app.rag.agentic.dedup</i>"]
    DD --> RR["⑥ Rerank por LLM<br/><i>app.rag.agentic.rerank</i>"]
    RR --> TK["⑦ Corte em Top-K"]
    TK --> OUT["Documentos finais"]

    style RW fill:#e3f2fd,stroke:#1565c0
    style MQ fill:#e3f2fd,stroke:#1565c0
    style DD fill:#e8f5e9,stroke:#2e7d32
    style RR fill:#e8f5e9,stroke:#2e7d32
    style TK fill:#e8f5e9,stroke:#2e7d32
```

Legenda: 🟦 azul = técnicas que **aumentam o recall**; 🟩 verde = técnicas que **aumentam a precisão**.

---

## 3. As técnicas, uma a uma

Para cada técnica você encontra: **o que é**, **que problema resolve**, **como está implementada**, **parâmetros**, **custo** e **quando usar**.

### 3.1 Busca vetorial com limiar de similaridade (a base)

**O que é.** A etapa fundamental: transforma a consulta em embedding e pede ao vector store os `topK` chunks mais próximos, descartando os que tiverem score abaixo de `similarityThreshold`.

**Implementação.** `VectorStoreDocumentRetriever` do Spring AI, construído **a cada requisição** em `AgenticRetrievalPipeline.buildRetriever(...)`, porque carrega parâmetros por chamada (store, topK, limiar, filtro). É um objeto barato, sem I/O na construção.

**Parâmetros (por requisição, não no YAML):**

| Parâmetro | Chat | Painel admin | MCP |
|---|---|---|---|
| `topK` | definido na UI (padrão do Spring AI: 4) | definido na UI | argumento da ferramenta, `1..20`, padrão `5` |
| `similarityThreshold` | definido na UI (padrão: `0.0` = aceita tudo) | definido na UI | argumento da ferramenta, padrão `profiles.mcp.default-similarity-threshold` (`0.5`) |

**Como afeta a qualidade:**

```mermaid
xychart-beta
    title "Efeito do limiar de similaridade (ilustrativo)"
    x-axis "similarityThreshold" [0.0, 0.2, 0.4, 0.5, 0.6, 0.7, 0.8, 0.9]
    y-axis "Qualidade (%)" 0 --> 100
    line "Recall" [100, 98, 92, 85, 72, 55, 35, 15]
    line "Precisão" [30, 38, 55, 68, 78, 86, 92, 96]
```

- **Limiar baixo** → traz quase tudo (recall alto), mas com muito ruído (precisão baixa).
- **Limiar alto** → só traz o que é muito parecido (precisão alta), mas perde trechos relevantes escritos com outras palavras (recall baixo).
- Um valor entre **0.5 e 0.7** costuma ser um bom ponto de partida para embeddings da OpenAI.

> 💡 O **reescrita da consulta** (3.3) torna o limiar mais "seguro": como a consulta reescrita é mais próxima do vocabulário dos documentos, os trechos relevantes tendem a ter scores maiores e sobrevivem a limiares mais altos.

### 3.2 Filtro de metadados

**O que é.** Restringe a busca vetorial a documentos cujos **metadados** satisfazem condições (ex.: `source == 'readme.md'`). O filtro é aplicado **dentro do vector store**, antes do ranqueamento — não é um pós-processamento.

**Que problema resolve.** Similaridade semântica não sabe nada sobre "de onde veio" o documento. Se o usuário quer "a política de férias **do Confluence**", o filtro garante que só documentos daquela origem concorram.

**Implementação.**

```mermaid
flowchart LR
    subgraph "Chat / Painel admin"
        TXT["Texto portável<br/><code>source == 'readme.md'</code>"] --> PARSE["ValidatedFilter.parse()<br/>FilterExpressionTextParser"]
    end
    subgraph "Ferramenta MCP"
        JSON["SearchFilter (JSON)<br/>logic + conditions"] --> FAC["VectorStoreFilterFactory"]
        FAC --> SF["SimpleStoreFilter"]
        FAC --> PF["PgVectorStoreFilter"]
        FAC --> RF["RedisStoreFilter<br/>só campos indexados"]
    end
    PARSE --> VF["ValidatedFilter<br/>expression + canonical"]
    SF --> VF
    PF --> VF
    RF --> VF
    VF --> RET["VectorStoreDocumentRetriever<br/>.filterExpression()"]
```

- O MCP expõe a ferramenta **`describeRagFilterSchema`** para o agente descobrir, antes de filtrar, quais campos e operadores cada store aceita.
- **Simple** e **pgvector** têm *schema aberto* (qualquer chave de metadado). **Redis** só filtra campos declarados em `app.rag.redis.stores[].metadata-fields`, com operadores por tipo (`TAG`, `TEXT`, `NUMERIC`).
- Validações comuns (`ConditionFilter`): 1–10 condições, chaves `^[A-Za-z_][A-Za-z0-9_]{0,63}$`, strings até 256 caracteres, listas `IN/NIN` com 1–50 valores, `GT/GTE/LT/LTE` só com números. Expressões de texto limitadas a 1000 caracteres.
- A forma `canonical` do filtro entra na **chave do cache** MCP (seção 5.4), então buscas iguais com filtros diferentes não se confundem.

**Efeito na qualidade:** aumenta fortemente a **precisão** (elimina documentos de origens erradas) sem custo de LLM. Se o filtro for restritivo demais, derruba o recall a zero — use com intenção.

### 3.3 Reescrita da consulta (Query Rewrite)

**O que é.** Um LLM auxiliar reescreve a pergunta do usuário em uma forma **clara, concisa e específica**, mais adequada para busca vetorial.

**Que problema resolve.** Perguntas reais são vagas, coloquiais, cheias de ruído ("oi, então, queria saber como faz aquele negócio de subir o app localmente, sabe?"). O embedding dessa frase fica "diluído" por palavras irrelevantes e não se aproxima bem dos chunks técnicos.

**Exemplo:**

| Antes | Depois |
|---|---|
| "oi, então, queria saber como faz aquele negócio de subir o app localmente, sabe?" | "Como executar a aplicação localmente" |
| "dá pra usar redis nisso?" | "Configuração do Redis como vector store" |

**Implementação.** `RewriteQueryTransformer` do Spring AI (bean em `AgenticRetrievalConfig`), rodando sobre o **modelo auxiliar** com `temperature=0`.

**Parâmetros:**

```yaml
app.rag.agentic:
  query-rewrite:
    enabled: true          # padrão: true
  auxiliary:
    model: gpt-4.1-nano
    rewrite-expand-max-tokens: 256
```

**Custo:** +1 chamada de LLM (pequena) por busca.

**Efeito:** ↑ **recall** e ↑ **precisão** ao mesmo tempo — é a técnica de melhor custo-benefício, por isso vem ligada por padrão.

```mermaid
flowchart LR
    A["Pergunta vaga<br/>embedding 'diluído'"] -->|sem rewrite| B["Scores baixos<br/>(0.45 – 0.55)<br/>muitos cortados<br/>pelo limiar"]
    A -->|com rewrite| C["Consulta focada<br/>embedding 'nítido'"] --> D["Scores altos<br/>(0.70 – 0.85)<br/>trechos certos<br/>passam do limiar"]
```

**Quando desligar:** se as consultas já chegam bem formuladas (ex.: vêm de outro agente — o perfil MCP trata isso automaticamente com o portão adaptativo), ou se a latência for crítica.

### 3.4 Expansão em múltiplas consultas (Multi-Query)

**O que é.** O LLM auxiliar gera **N variações** da consulta, cobrindo **perspectivas diferentes** da mesma dúvida. Cada variação vira uma busca vetorial independente e os resultados são unidos.

**Que problema resolve.** Um único embedding representa um único "ângulo" da pergunta. Se a resposta está escrita com outro vocabulário ou em outro contexto, ela pode ficar fora do top-K. Várias formulações **cobrem mais território** no espaço vetorial.

```mermaid
flowchart TD
    Q["Consulta reescrita:<br/>'Como configurar autenticação JWT'"] --> V0["Q0: Como configurar autenticação JWT<br/>(include-original)"]
    Q --> V1["Q1: Propriedades de configuração do token JWT"]
    Q --> V2["Q2: Geração e validação de tokens de acesso"]
    Q --> V3["Q3: Segredo, expiração e emissor do JWT"]
    V0 --> S0["busca → docs A, B, C"]
    V1 --> S1["busca → docs B, D"]
    V2 --> S2["busca → docs E, A"]
    V3 --> S3["busca → docs D, F"]
    S0 & S1 & S2 & S3 --> J["Join: A, B, C, D, E, F<br/>(6 docs distintos vs. 3 com 1 consulta)"]
```

**Implementação.** `MultiQueryExpander` do Spring AI. Só é criado se `multi-query.enabled=true`.

**Parâmetros:**

```yaml
app.rag.agentic:
  multi-query:
    enabled: false          # padrão: false (custo alto)
    count: 3                # número de variações geradas
    include-original: true  # inclui também a consulta de entrada na lista
```

> ⚠️ **Detalhe importante:** nos perfis DEFAULT/Chat, a expansão roda **depois** da reescrita, então "original" em `include-original` significa a consulta **já reescrita**, não o texto literal do usuário.

**Custo:** +1 chamada de LLM + até **N+1 buscas vetoriais** (cada busca = 1 chamada de embedding + 1 consulta ao store). Com `count: 3` e `include-original: true`, são 4 buscas.

**Efeito:** ↑↑ **recall** (é a técnica que mais amplia cobertura), mas ↓ **precisão** se usada sozinha — variações mais "distantes" trazem documentos marginalmente relacionados. Por isso combina muito bem com **dedup** e **rerank** (seção 6).

**Quando ligar:** bases grandes e heterogêneas; perguntas abertas/exploratórias; quando o recall está claramente baixo ("eu sei que isso está na base, mas a busca não acha").

### 3.5 Junção dos resultados (Document Joiner)

**O que é.** Une as listas de documentos de todas as consultas em uma só.

**Implementação.** `ConcatenationDocumentJoiner` do Spring AI. Ele:

1. concatena todas as listas;
2. remove documentos com o **mesmo id** (o mesmo chunk encontrado por duas consultas);
3. ordena por **score decrescente**.

**Parâmetros:** nenhum. Sempre ativo.

**Efeito:** necessário para multi-query funcionar; elimina a duplicação mais óbvia. Mas **não** pega duplicatas de conteúdo com ids diferentes — para isso existe o próximo passo.

### 3.6 Deduplicação por conteúdo

**O que é.** Remove chunks **quase idênticos** que têm **ids diferentes**.

**Que problema resolve.** Situações comuns no projeto:

- O mesmo arquivo importado duas vezes (ex.: via GitHub e via upload manual).
- Chunks com sobreposição de fronteira (o final de um é o início de outro).
- Documentos replicados entre páginas do Confluence.

Sem dedup, o top-K pode ter 3 cópias do mesmo parágrafo, **desperdiçando slots** que poderiam trazer informação nova.

**Implementação.** `ContentHashDedupPostProcessor`, um `DocumentPostProcessor` **local, sem LLM**:

```mermaid
flowchart LR
    D["Texto do chunk"] --> N1["strip() + lowercase"]
    N1 --> N2["colapsa espaços<br/>em branco"]
    N2 --> N3["primeiros<br/>hash-prefix-chars<br/>caracteres"]
    N3 --> K{"Chave já<br/>vista?"}
    K -->|não| KEEP["✅ mantém"]
    K -->|sim| DROP["🗑️ descarta"]
```

Como o joiner já ordenou por score, **a primeira ocorrência mantida é sempre a de maior score**.

**Parâmetros:**

```yaml
app.rag.agentic:
  dedup:
    enabled: true            # padrão: true
    hash-prefix-chars: 300   # tamanho do prefixo comparado
```

**Ajuste de `hash-prefix-chars`:**

| Valor | Comportamento |
|---|---|
| Pequeno (ex.: 100) | Agressivo: chunks que só **começam** igual são considerados duplicados. Risco de descartar chunks diferentes que compartilham um cabeçalho/preâmbulo. |
| Médio (300, padrão) | Equilíbrio bom para chunks do `TokenTextSplitter` (~800 tokens). |
| Grande (ex.: 2000) | Conservador: só remove cópias praticamente exatas. |

**Custo:** desprezível (CPU local). **Efeito:** ↑ **precisão** e ↑ **diversidade** do top-K. Pode ficar sempre ligado.

### 3.7 Reranqueamento por LLM (Rerank / Relevance Filter)

**O que é.** Um LLM auxiliar **lê os candidatos** e dá a cada um uma nota de relevância de `0.0` a `1.0` em relação à pergunta. Documentos abaixo de `min-score` são descartados e o restante é **reordenado** pela nota do LLM.

**Que problema resolve.** Similaridade vetorial mede "parecença de significado", não "responde à pergunta". Um trecho pode ser semanticamente próximo (mesmo assunto, mesmas palavras) e **não conter a resposta**. O LLM consegue fazer essa distinção.

**Exemplo:**

| Pergunta: "Qual o tempo de expiração do JWT?" | Score vetorial | Nota do LLM | Resultado |
|---|---|---|---|
| "`app.jwt.expiration-ms` define a validade do token, padrão 86400000 (24h)." | 0.78 | 0.95 | ✅ 1º lugar |
| "O JWT é assinado com a chave definida em `app.jwt.secret`." | 0.81 | 0.35 | 🗑️ descartado |
| "Tokens JWT são compostos por header, payload e assinatura." | 0.80 | 0.20 | 🗑️ descartado |

Note que o documento mais útil **não era o de maior score vetorial**.

**Implementação.** `LlmRelevanceFilterPostProcessor`:

- **Uma única chamada em lote** com todos os candidatos (não uma por documento) → latência limitada.
- Cada documento é truncado em `max-content-chars` no prompt para controlar custo.
- A nota do LLM é guardada no metadado `agenticRerankScore`; o **score vetorial original é preservado** (as escalas são diferentes).
- Se houver 0 ou 1 documento, a etapa é pulada (não há o que reordenar).
- Julga contra a **pergunta original**, não a reescrita.

**Parâmetros:**

```yaml
app.rag.agentic:
  rerank:
    enabled: false          # padrão: false
    min-score: 0.5          # nota mínima do LLM para manter o documento
    max-content-chars: 500  # quanto de cada documento o LLM lê
  auxiliary:
    rerank-max-tokens: 512  # orçamento de saída da chamada de rerank
```

**Ajustes:**

- `min-score` alto (0.7+) → só o que claramente responde; pode esvaziar o resultado.
- `min-score` baixo (0.3) → usa o LLM mais para **reordenar** do que para filtrar.
- `max-content-chars` maior → julgamento mais preciso, prompt mais caro. Se seus chunks têm a informação-chave no meio/fim, aumente.
- `rerank-max-tokens` precisa caber um par `{index, score}` por candidato. Se usar `topK` alto com multi-query (muitos candidatos), aumente.

**Custo:** +1 chamada de LLM (maior que a de rewrite, pois o prompt carrega os documentos).

**Efeito:** ↑↑ **precisão** — é a técnica mais forte para eliminar ruído. Não melhora recall (só trabalha sobre o que já foi encontrado).

### 3.8 Corte final em Top-K

**O que é.** Depois de todas as etapas, a lista é limitada a `topK` documentos.

**Por que é necessário.** Com multi-query, o join pode juntar até `topK × (N+1)` candidatos. O corte garante que o consumidor recebe o tamanho pedido — mas agora escolhido entre um conjunto **maior e melhor filtrado**.

**Onde se aplica.** Perfis **DEFAULT** (painel admin) e **MCP**. No **chat**, o pipeline é montado como um `RetrievalAugmentationAdvisor` do Spring AI, que aplica os pós-processadores (dedup, rerank) mas **não** faz esse corte final — com multi-query ligado, o chat pode receber mais de `topK` trechos no contexto.

### 3.9 Tratamento de contexto vazio

**O que é.** Define o que acontece no **chat** quando nenhum documento relevante é encontrado.

**Implementação.** `ContextualQueryAugmenter` do Spring AI, com `allowEmptyContext`.

```yaml
app.rag.agentic:
  empty-context:
    allow-empty: false   # padrão: false
```

| Valor | Comportamento | Quando usar |
|---|---|---|
| `false` | O LLM é instruído a **dizer ao usuário que não encontrou informação** na base, em vez de responder. | Produção / bases de conhecimento oficiais: evita alucinações "com cara de verdade". |
| `true` | O LLM responde com seu conhecimento geral mesmo sem contexto. | Assistente de uso geral, onde a base é só um complemento. |

**Efeito:** não muda o que é recuperado, mas muda a **confiabilidade da resposta final** — fecha a porta para respostas sem fundamentação. Combina com limiar alto e rerank: quanto mais rigorosa a filtragem, mais frequentemente o contexto será vazio, e mais importante é esse comportamento estar correto.

### 3.10 Modelo auxiliar dedicado

**O que é.** Todas as etapas que usam LLM (rewrite, multi-query, rerank) rodam em um **modelo separado** do modelo principal do chat.

**Por quê:**

- **Custo:** essas chamadas acontecem a **cada busca**; um modelo pequeno (`gpt-4.1-nano`) custa uma fração do principal.
- **Latência:** modelos pequenos respondem mais rápido.
- **Determinismo:** `temperature=0` → a mesma consulta gera a mesma reescrita. Isso é o que torna o **cache do MCP seguro** (seção 5.4).
- **Não há necessidade de criatividade:** reescrever e pontuar são tarefas objetivas.

```yaml
app.rag.agentic:
  auxiliary:
    model: gpt-4.1-nano
    rewrite-expand-max-tokens: 256   # rewrite e multi-query
    rerank-max-tokens: 512           # rerank
```

> Implementação: `AgenticRetrievalConfig.withAuxiliaryOptions(...)` / `withRerankOptions(...)` aplicam essas opções sobre um clone do `ChatClient.Builder` autoconfigurado. Isso é feito "inline" (e não como um novo `@Bean ChatClient.Builder`) para não fazer o builder padrão do Spring AI deixar de existir para o `ChatService`.

---

## 4. Perfis de recuperação: DEFAULT, Chat e MCP

O mesmo pipeline se comporta de forma diferente conforme **quem está chamando**:

```mermaid
flowchart TD
    START{Quem chamou?}
    START -->|Usuário no chat| CHAT
    START -->|Usuário no painel admin| DEF
    START -->|Agente externo via MCP| MCP

    subgraph CHAT["💬 Chat (RetrievalAugmentationAdvisor)"]
        C1["Roda tudo que está habilitado"] --> C2["Aplica empty-context"] --> C3["Sem corte final em topK"]
    end
    subgraph DEF["🔍 DEFAULT (painel admin)"]
        D1["Roda tudo que está habilitado"] --> D2["Corte em topK"]
    end
    subgraph MCP["🤖 MCP (searchRagDocuments)"]
        M1["Cache"] --> M2["Busca base"] --> M3["Portão adaptativo"] --> M4["Rewrite/expansão só se necessário"] --> M5["Corte em topK"] --> M6["Orçamento de resposta"]
    end
```

| Característica | Chat | DEFAULT (admin) | MCP |
|---|---|---|---|
| Rewrite | se `query-rewrite.enabled` | se `query-rewrite.enabled` | se habilitado **e** `use-rewrite` **e** busca base não confiante |
| Multi-query | se `multi-query.enabled` | se `multi-query.enabled` | se habilitado **e** `use-multi-query` **e** não confiante |
| Dedup | se `dedup.enabled` | se `dedup.enabled` | se `dedup.enabled` |
| Rerank | se `rerank.enabled` | se `rerank.enabled` | se habilitado **e** `use-rerank` |
| Portão adaptativo | ❌ | ❌ | ✅ |
| Cache Redis | ❌ | ❌ | ✅ |
| Corte em topK | ❌ | ✅ | ✅ |
| Trimming da resposta | ❌ | ❌ | ✅ |
| Contexto vazio | ✅ `empty-context` | n/a | n/a |

**Por que o MCP é diferente?** Porque **quem chama é outro LLM**:

1. Agentes já costumam escrever consultas **focadas** — reescrever de novo frequentemente é desperdício.
2. Agentes podem chamar a ferramenta **várias vezes no mesmo loop de raciocínio**, inclusive com a mesma consulta — o custo multiplica rápido.
3. O agente **paga em tokens** cada caractere da resposta, no próprio contexto dele.

> As chaves `use-*` do perfil MCP são **adicionais** às chaves `enabled` globais: uma etapa só roda no MCP se o seu bean existir (`*.enabled: true`) **e** o perfil permitir (`use-*: true`).

---

## 5. Técnicas exclusivas do perfil MCP

Fluxo completo do perfil MCP:

```mermaid
flowchart TD
    IN["searchRagDocuments(query, topK, threshold, filter)"] --> CK{"cache.enabled?"}
    CK -->|sim| GET{"Hit no Redis?"}
    GET -->|sim| HIT["⚡ Devolve resultado em cache<br/>0 LLM · 0 buscas"]
    GET -->|não| BASE
    CK -->|não| BASE

    BASE["Busca base com a consulta ORIGINAL<br/>(sem LLM)"] --> GATE{"Portão adaptativo:<br/>hits ≥ min-hits E<br/>maior score ≥ confident-score?"}
    GATE -->|"sim (confiante)"| SKIP["Usa a busca base como está"]
    GATE -->|"não"| ALT{"use-multi-query<br/>e multi-query.enabled?"}
    ALT -->|sim| MERGED["1 chamada LLM:<br/>rewrite + N variações<br/>(RewriteAndExpandQueryExpander)"]
    ALT -->|não| REW["1 chamada LLM:<br/>só rewrite"]
    MERGED --> PAR["Buscas em paralelo<br/>(virtual threads)"]
    REW --> ONE["1 busca extra"]
    PAR --> JOIN["Join: busca base + alternativas"]
    ONE --> JOIN

    SKIP --> DEDUP
    JOIN --> DEDUP["Dedup por conteúdo"]
    DEDUP --> RR{"use-rerank?"}
    RR -->|sim| RERANK["Rerank LLM"]
    RR -->|não| TOPK
    RERANK --> TOPK["Corte em topK"]
    TOPK --> PUT["Grava no cache (TTL)"]
    PUT --> TRIM["Trimming: metadados, conteúdo,<br/>orçamento total"]
    HIT --> TRIM
    TRIM --> OUT["Resposta ao agente"]
```

### 5.1 Portão adaptativo (Adaptive Gate)

**O que é.** Antes de gastar qualquer chamada de LLM, faz uma **busca simples** com a consulta original. Se ela já parece boa, **pula** rewrite e expansão.

**Critério de "confiante":**

```
quantidade de resultados ≥ min-hits   E   maior score ≥ confident-score
```

**Parâmetros:**

```yaml
app.rag.agentic.profiles.mcp:
  adaptive:
    enabled: true
    confident-score: 0.75
    min-hits: 1
```

**Efeito:** a maioria das consultas bem formuladas de um agente custa **zero chamadas de LLM extras**. As técnicas caras ficam reservadas para quando de fato agregam — consultas vagas ou sem resultado bom.

A busca base **não é desperdiçada** quando o portão escala: seus resultados entram no join junto com os das consultas alternativas.

**Ajustes:**

| `confident-score` | Efeito |
|---|---|
| Mais baixo (0.6) | Escala menos → mais barato, menos ganho de recall. |
| Mais alto (0.85) | Escala quase sempre → comportamento próximo do perfil DEFAULT. |

`min-hits` maior (ex.: 3) exige que haja **vários** bons resultados, não apenas um, para ser considerado confiante — útil quando o agente pede `topK` alto.

### 5.2 Reescrita + expansão fundidas em uma única chamada

Quando o portão escala **e** multi-query está habilitado no MCP, em vez de 2 chamadas sequenciais (rewrite → expansão), o `RewriteAndExpandQueryExpander` faz **uma só**, pedindo ao LLM uma saída estruturada:

```json
{ "rewritten": "consulta reescrita", "variants": ["variação 1", "variação 2", "variação 3"] }
```

**Ganho:** −1 chamada de LLM e −1 ida-e-volta de latência por busca. Esse bean só é criado quando `query-rewrite.enabled` **e** `multi-query.enabled` estão `true`.

### 5.3 Busca paralela com virtual threads

As consultas alternativas são buscadas **concorrentemente**, uma *virtual thread* do Java 21 por consulta (cada busca é I/O bloqueante: embedding + vector store). Com 4 consultas, a latência fica próxima de **1 busca**, não de 4.

```mermaid
gantt
    title Latência das buscas alternativas (ilustrativo)
    dateFormat X
    axisFormat %L ms
    section Sequencial
    Q1 :0, 150
    Q2 :150, 300
    Q3 :300, 450
    Q4 :450, 600
    section Paralelo (virtual threads)
    Q1 :0, 150
    Q2 :0, 160
    Q3 :0, 140
    Q4 :0, 155
```

> No perfil DEFAULT (painel admin), as buscas de cada consulta expandida são feitas em sequência.

### 5.4 Cache de resultados no Redis

**O que é.** O resultado final (após dedup/rerank/topK) é guardado no Redis da própria aplicação.

**Chave:**

```
rag:agentic:mcp:<storeId>::<consulta normalizada>::<topK>::<threshold>::<filtro canônico>
```

A consulta é normalizada com `strip()` + `lowercase`, então `"Como rodar o app?"` e `"  como rodar o app?"` compartilham a mesma entrada.

**Parâmetros:**

```yaml
app.rag.agentic:
  cache:
    enabled: true
    ttl-seconds: 600   # 10 minutos
```

**Invalidação:** sempre que documentos são **adicionados ou removidos** de um store (`DocumentManagementService.addAndRegister` / `removeAndUnregister`), **todas** as entradas daquele store são apagadas. Você nunca recebe resultado velho depois de uma importação.

**Por que é seguro:** o modelo auxiliar roda com `temperature=0`, então a mesma consulta produziria o mesmo resultado de qualquer forma.

**Benefícios de usar Redis (e não memória local):** o cache sobrevive a reinícios e é compartilhado entre instâncias.

**Efeito na qualidade:** nenhum (o resultado é idêntico). **Efeito no custo:** um acerto custa **0 chamadas de LLM e 0 buscas vetoriais**.

### 5.5 Orçamento de resposta (trimming)

O agente que chama a ferramenta MCP paga cada caractere em tokens. Então, antes de responder:

1. **Metadados:** mantém só as chaves em `metadata-keys` (padrão: `source`, `title`, `url`).
2. **Conteúdo por resultado:** trunca em `max-content-chars` (padrão: 1500).
3. **Orçamento total:** soma o conteúdo dos resultados na ordem; quando o próximo estouraria `max-total-chars` (padrão: 6000), para. O primeiro resultado é sempre incluído.
4. **Score:** arredondado para 2 casas.

```yaml
app.rag.agentic.profiles.mcp:
  max-content-chars: 1500
  max-total-chars: 6000
  metadata-keys: [ source, title, url ]
```

**Efeito:** a resposta fica **compacta e previsível**, protegendo a janela de contexto do agente. Como os resultados já chegam ordenados pelo mais relevante, o que é cortado é sempre o menos relevante.

---

## 6. Como as técnicas se combinam

As técnicas não são independentes: elas foram pensadas para **compensar as fraquezas umas das outras**.

### 6.1 O padrão "abrir a rede, depois filtrar"

```mermaid
flowchart LR
    subgraph Abre["🟦 Abre a rede (↑ recall)"]
        RW[Rewrite] --> MQ[Multi-Query]
    end
    subgraph Busca
        VS[Busca vetorial<br/>+ filtro + limiar]
    end
    subgraph Fecha["🟩 Filtra (↑ precisão)"]
        DD[Dedup] --> RR[Rerank] --> TK[Top-K]
    end
    Abre --> Busca --> Fecha
```

Imagine um funil:

```
                ┌───────────────────────────────────────┐
  Multi-Query → │  4 consultas × topK 5 = até 20 docs   │  muitos candidatos (recall alto)
                └─────────────┐           ┌─────────────┘
                   Join   →   │  14 docs  │                 ids repetidos removidos
                              └──┐     ┌──┘
                   Dedup   →     │ 11  │                    cópias de conteúdo removidas
                                 └┐   ┌┘
                   Rerank   →     │ 6 │                     só o que responde à pergunta
                                  └┬──┘
                   Top-K    →      5                        tamanho final pedido
```

### 6.2 Combinações e seus efeitos

| Combinação | Recall | Precisão | Por que funciona (ou não) |
|---|:---:|:---:|---|
| Só busca vetorial | ● | ● | Base. Sensível à redação da pergunta. |
| + Rewrite | ●● | ●● | Consulta mais nítida melhora as duas métricas. Melhor custo-benefício. |
| + Multi-Query (sem rerank) | ●●● | ● | Cobre mais território, mas traz candidatos marginais. **Risco de ruído.** |
| + Multi-Query + Dedup | ●●● | ●● | Dedup remove as cópias que multi-query tende a gerar (vários ângulos acham o mesmo trecho re-ingerido). |
| + Rerank (sem multi-query) | ●● | ●●● | Ótima precisão, mas o rerank só pode escolher dentre o que a busca simples achou. |
| **Rewrite + Multi-Query + Dedup + Rerank** | ●●● | ●●● | **Melhor qualidade.** Multi-query fornece candidatos variados; rerank escolhe os que respondem. Mais caro. |
| Filtro de metadados + qualquer uma | — | ↑ | Restringe o universo antes de tudo; ortogonal às demais. |
| Limiar alto + Rewrite | ●● | ●●● | Rewrite eleva os scores dos relevantes, permitindo um limiar alto sem perder recall. |

### 6.3 Sinergias específicas

**Multi-Query ↔ Rerank (a dupla mais importante).** Sozinha, multi-query aumenta recall mas polui o resultado. Sozinho, rerank tem pouco material para trabalhar. Juntas: multi-query entrega um **conjunto grande e diverso**, rerank **escolhe os melhores** dele. É o motivo de existir o corte em top-K **depois** do rerank.

**Multi-Query ↔ Dedup.** Várias formulações da mesma pergunta tendem a encontrar **o mesmo trecho em cópias diferentes** (ex.: README importado do GitHub e por upload). O joiner só elimina ids repetidos; o dedup elimina o conteúdo repetido. Sem ele, o top-K fica com cópias.

**Dedup → Rerank (ordem importa).** Dedup roda **antes** do rerank, então o LLM recebe menos documentos → prompt menor, mais barato, e o `rerank-max-tokens` é suficiente.

**Rewrite ↔ Limiar de similaridade.** Uma consulta mais próxima do vocabulário dos documentos produz scores maiores para os trechos relevantes. Isso permite subir o limiar (mais precisão) sem cortar o que importa.

**Rerank ↔ Contexto vazio.** Com rerank rigoroso, às vezes nada sobra. Com `allow-empty: false`, o chat diz honestamente "não encontrei" — em vez de responder sem base.

**Portão adaptativo ↔ Rewrite/Multi-Query.** O portão transforma técnicas caras em técnicas **sob demanda**: só rodam quando a busca simples falhou. Você ganha a qualidade delas nos casos difíceis sem pagar nos fáceis.

**Cache ↔ Modelo auxiliar determinístico.** `temperature=0` garante que a resposta cacheada é a mesma que seria recomputada.

### 6.4 Visão de custo × qualidade

```mermaid
quadrantChart
    title Custo vs. qualidade das configurações
    x-axis "Custo baixo" --> "Custo alto"
    y-axis "Qualidade baixa" --> "Qualidade alta"
    quadrant-1 "Máxima qualidade"
    quadrant-2 "Ponto ideal"
    quadrant-3 "Básico"
    quadrant-4 "Evitar"
    "Só busca vetorial": [0.08, 0.25]
    "+ Dedup": [0.1, 0.32]
    "Rewrite + Dedup (padrão)": [0.25, 0.55]
    "MCP adaptativo + cache": [0.15, 0.58]
    "Rewrite + Rerank": [0.48, 0.75]
    "Multi-Query sem Rerank": [0.62, 0.42]
    "Tudo ligado": [0.85, 0.9]
```

---

## 7. Custo de cada configuração

Custo **por busca**. "Busca" = 1 chamada de embedding + 1 consulta ao vector store.

### 7.1 Perfis DEFAULT e Chat

| Configuração | Chamadas LLM auxiliar | Buscas vetoriais |
|---|:---:|:---:|
| Tudo desligado | 0 | 1 |
| Rewrite (padrão) | 1 | 1 |
| Rewrite + Multi-Query (`count: 3`, `include-original: true`) | 2 | 4 |
| Rewrite + Rerank | 2 | 1 |
| Rewrite + Multi-Query + Rerank | 3 | 4 |

### 7.2 Perfil MCP

| Situação | Chamadas LLM auxiliar | Buscas vetoriais |
|---|:---:|:---:|
| Acerto no cache | 0 | 0 |
| Busca base confiante | 0 | 1 |
| Não confiante, só rewrite | 1 | 2 (base + reescrita) |
| Não confiante, rewrite + multi-query (fundidas) | **1** | 5 (base + reescrita + 3 variações, em paralelo) |
| + rerank (qualquer caso acima, exceto cache) | +1 | — |

> **Por que multi-query vem desligado por padrão?** A ferramenta MCP pode ser chamada dezenas de vezes dentro do loop de um agente. Com multi-query, cada chamada multiplica as buscas por 4–5. O custo cresce muito rápido.

---

## 8. Resiliência: tudo "falha aberto"

Nenhuma técnica opcional pode **derrubar uma busca**. Se algo falha, o pipeline segue com o melhor resultado disponível:

| Componente | Em caso de erro |
|---|---|
| `RewriteAndExpandQueryExpander` | Loga *warning* e usa a consulta original. |
| `LlmRelevanceFilterPostProcessor` | Loga *warning* e devolve os documentos **sem filtrar**. |
| `RedisMcpResultCache` | Loga *warning* e trata como *cache miss* / no-op. Redis fora do ar não bloqueia buscas. |

```mermaid
flowchart LR
    A["Etapa opcional"] --> B{Sucesso?}
    B -->|sim| C["Resultado melhorado"]
    B -->|não| D["⚠️ log warning"] --> E["Resultado da etapa anterior"]
    C --> F["Próxima etapa"]
    E --> F
```

Ou seja: **no pior caso, você tem a qualidade do RAG simples**, nunca menos.

---

## 9. Observabilidade: métricas e logs

### 9.1 Métricas (Micrometer)

Expostas em `/actuator/metrics` (`management.endpoints.web.exposure.include: health,metrics`):

| Métrica | Tags | O que mostra |
|---|---|---|
| `rag.agentic.stage` | `stage` = `retrieve` \| `rewrite` \| `expand` \| `rerank`; `skipped` = `true` \| `false` | Quantas vezes cada etapa rodou ou foi pulada (perfil MCP). Ex.: proporção de `rewrite skipped=true` = eficácia do portão adaptativo. |
| `rag.agentic.cache` | `result` = `hit` \| `miss` | Taxa de acerto do cache MCP. |
| `gen_ai.client.token.usage` | (Spring AI) | Tokens consumidos — compare custo entre configurações. |

Exemplos:

```bash
curl localhost:8080/actuator/metrics/rag.agentic.cache?tag=result:hit
curl localhost:8080/actuator/metrics/rag.agentic.stage?tag=stage:rewrite&tag=skipped:true
```

### 9.2 Logs

Ative o nível `DEBUG` para ver cada etapa, a consulta reescrita, quantos documentos entraram e saíram de cada fase, e as decisões do portão adaptativo:

```yaml
logging:
  level:
    io.tonyblack10.aiplayground.rag.retrieval: DEBUG
```

Saída típica:

```
MCP profile: cache miss for store='redisVectorStore' key='...'
MCP profile: baseline similarity search returned 2 document(s) for 'jwt expiration'
MCP profile: adaptive gate confident=false (enabled=true) -> escalating to rewrite/expansion
MCP profile: rewrite/expansion produced 1 alternate query
MCP profile: joined baseline + alternates into 4 document(s)
MCP profile: dedup 4 -> 3 document(s)
MCP retrieval: confident=false rewriteRan=true rerankRan=false baseline=2 final=3
```

---

## 10. Receitas de configuração

### 10.1 Padrão equilibrado (configuração atual)

Boa qualidade com custo baixo. Recomendado para a maioria dos casos.

```yaml
app.rag.agentic:
  query-rewrite: { enabled: true }
  multi-query:   { enabled: false }
  dedup:         { enabled: true, hash-prefix-chars: 300 }
  rerank:        { enabled: false }
```

Equivalente em `application.properties`:

```properties
app.rag.agentic.query-rewrite.enabled=true
app.rag.agentic.multi-query.enabled=false
app.rag.agentic.dedup.enabled=true
app.rag.agentic.dedup.hash-prefix-chars=300
app.rag.agentic.rerank.enabled=false
```

### 10.2 Máxima qualidade

Bases grandes/heterogêneas, perguntas abertas, quando a resposta certa importa mais que o custo.

```yaml
app.rag.agentic:
  query-rewrite: { enabled: true }
  multi-query:   { enabled: true, count: 3, include-original: true }
  dedup:         { enabled: true, hash-prefix-chars: 300 }
  rerank:        { enabled: true, min-score: 0.5, max-content-chars: 800 }
  auxiliary:
    rerank-max-tokens: 1024     # mais candidatos para pontuar
  empty-context: { allow-empty: false }
```

Equivalente em `application.properties`:

```properties
app.rag.agentic.query-rewrite.enabled=true
app.rag.agentic.multi-query.enabled=true
app.rag.agentic.multi-query.count=3
app.rag.agentic.multi-query.include-original=true
app.rag.agentic.dedup.enabled=true
app.rag.agentic.dedup.hash-prefix-chars=300
app.rag.agentic.rerank.enabled=true
app.rag.agentic.rerank.min-score=0.5
app.rag.agentic.rerank.max-content-chars=800
# mais candidatos para pontuar
app.rag.agentic.auxiliary.rerank-max-tokens=1024
app.rag.agentic.empty-context.allow-empty=false
```

No chat, use `topK` entre 4 e 6 e limiar entre 0.4 e 0.5 (o rerank cuida da precisão).

### 10.3 Mínima latência / custo

Demonstrações, testes de carga, ambientes sem orçamento de LLM.

```yaml
app.rag.agentic:
  query-rewrite: { enabled: false }
  multi-query:   { enabled: false }
  dedup:         { enabled: true }   # gratuito, mantenha
  rerank:        { enabled: false }
```

Equivalente em `application.properties`:

```properties
app.rag.agentic.query-rewrite.enabled=false
app.rag.agentic.multi-query.enabled=false
# gratuito, mantenha
app.rag.agentic.dedup.enabled=true
app.rag.agentic.rerank.enabled=false
```

Compense com um limiar de similaridade um pouco mais baixo (0.4) e um bom filtro de metadados.

### 10.4 Alta precisão, poucas alucinações (base de conhecimento oficial)

```yaml
app.rag.agentic:
  query-rewrite: { enabled: true }
  multi-query:   { enabled: false }
  dedup:         { enabled: true }
  rerank:        { enabled: true, min-score: 0.7 }
  empty-context: { allow-empty: false }
```

Equivalente em `application.properties`:

```properties
app.rag.agentic.query-rewrite.enabled=true
app.rag.agentic.multi-query.enabled=false
app.rag.agentic.dedup.enabled=true
app.rag.agentic.rerank.enabled=true
app.rag.agentic.rerank.min-score=0.7
app.rag.agentic.empty-context.allow-empty=false
```

### 10.5 MCP para agentes de alto volume

```yaml
app.rag.agentic:
  query-rewrite: { enabled: true }
  multi-query:   { enabled: true, count: 3 }   # disponível para o fallback
  cache:         { enabled: true, ttl-seconds: 1800 }
  profiles:
    mcp:
      use-rewrite: true
      use-multi-query: true      # só roda quando o portão escala, e fundido em 1 chamada
      use-rerank: false
      adaptive: { enabled: true, confident-score: 0.75, min-hits: 1 }
      max-total-chars: 4000
```

Equivalente em `application.properties`:

```properties
app.rag.agentic.query-rewrite.enabled=true
# disponível para o fallback
app.rag.agentic.multi-query.enabled=true
app.rag.agentic.multi-query.count=3
app.rag.agentic.cache.enabled=true
app.rag.agentic.cache.ttl-seconds=1800
app.rag.agentic.profiles.mcp.use-rewrite=true
# só roda quando o portão escala, e fundido em 1 chamada
app.rag.agentic.profiles.mcp.use-multi-query=true
app.rag.agentic.profiles.mcp.use-rerank=false
app.rag.agentic.profiles.mcp.adaptive.enabled=true
app.rag.agentic.profiles.mcp.adaptive.confident-score=0.75
app.rag.agentic.profiles.mcp.adaptive.min-hits=1
app.rag.agentic.profiles.mcp.max-total-chars=4000
```

> Atenção: habilitar `multi-query.enabled` globalmente também liga multi-query no **chat** e no **painel admin**. Se quiser multi-query apenas no MCP, avalie o impacto nos outros pontos de entrada.

---

## 11. Referência completa de parâmetros

Todos sob `app.rag.agentic` (classe `AgenticRetrievalProperties`).

| Propriedade | Padrão | Afeta | Descrição |
|---|---|---|---|
| `query-rewrite.enabled` | `true` | Todos | Liga a reescrita da consulta por LLM. |
| `multi-query.enabled` | `false` | Todos | Liga a expansão em múltiplas consultas. |
| `multi-query.count` | `3` | Todos | Número de variações geradas. |
| `multi-query.include-original` | `true` | Chat/DEFAULT | Inclui a consulta de entrada (já reescrita) na lista de consultas. |
| `dedup.enabled` | `true` | Todos | Liga a deduplicação por conteúdo. |
| `dedup.hash-prefix-chars` | `300` | Todos | Tamanho do prefixo normalizado comparado no dedup. |
| `rerank.enabled` | `false` | Todos | Liga o reranqueamento/filtro de relevância por LLM. |
| `rerank.min-score` | `0.5` | Todos | Nota mínima (0–1) do LLM para manter um documento. |
| `rerank.max-content-chars` | `500` | Todos | Caracteres de cada documento enviados ao LLM no rerank. |
| `empty-context.allow-empty` | `false` | Chat | Se `false`, o chat avisa que não encontrou contexto em vez de responder sem base. |
| `auxiliary.model` | `gpt-4.1-nano` | Todos | Modelo usado por rewrite, multi-query e rerank (`temperature=0`). |
| `auxiliary.rewrite-expand-max-tokens` | `256` | Todos | Máximo de tokens de saída do rewrite/expansão. |
| `auxiliary.rerank-max-tokens` | `512` | Todos | Máximo de tokens de saída do rerank. |
| `cache.enabled` | `true` | MCP | Liga o cache de resultados no Redis. |
| `cache.ttl-seconds` | `600` | MCP | Tempo de vida de cada entrada do cache. |
| `profiles.mcp.default-similarity-threshold` | `0.5` | MCP | Limiar usado quando o agente não informa `similarityThreshold`. |
| `profiles.mcp.max-content-chars` | `1500` | MCP | Truncamento do conteúdo de cada resultado. |
| `profiles.mcp.max-total-chars` | `6000` | MCP | Orçamento total de conteúdo da resposta. |
| `profiles.mcp.metadata-keys` | `[source, title, url]` | MCP | Metadados devolvidos ao agente. |
| `profiles.mcp.use-rewrite` | `true` | MCP | Permite rewrite no MCP (se o portão escalar). |
| `profiles.mcp.use-multi-query` | `false` | MCP | Permite multi-query no MCP (se o portão escalar). |
| `profiles.mcp.use-rerank` | `false` | MCP | Permite rerank no MCP. |
| `profiles.mcp.adaptive.enabled` | `true` | MCP | Liga o portão adaptativo. |
| `profiles.mcp.adaptive.confident-score` | `0.75` | MCP | Score mínimo do melhor resultado para considerar a busca base confiante. |
| `profiles.mcp.adaptive.min-hits` | `1` | MCP | Número mínimo de resultados para considerar a busca base confiante. |

**Parâmetros relacionados fora de `app.rag.agentic`:**

| Propriedade | Descrição |
|---|---|
| `spring.ai.openai.chat.options.model` | Modelo **principal** do chat (`gpt-4o-mini`), distinto do auxiliar. |
| `app.rag.redis.stores[].metadata-fields` | Campos de metadados indexados no Redis — os únicos filtráveis nesse store. |
| `management.endpoints.web.exposure.include` | Precisa conter `metrics` para expor `rag.agentic.*`. |

**Parâmetros por requisição:** `topK`, `similarityThreshold` e filtro (definidos na UI do chat, no painel admin ou como argumentos da ferramenta MCP).

---

## 12. Solução de problemas

| Sintoma | Causa provável | O que fazer |
|---|---|---|
| "A informação está na base, mas a busca não acha." | Recall baixo. | Ligue `query-rewrite`; reduza o limiar; aumente `topK`; ligue `multi-query`. Verifique se um filtro de metadados não está excluindo o documento. |
| Resultados com muito ruído / fora do assunto. | Precisão baixa. | Aumente o limiar; ligue `rerank`; use filtro de metadados. Se `multi-query` está ligado sem rerank, ligue o rerank. |
| Mesmo trecho aparece várias vezes. | Conteúdo re-ingerido com ids diferentes. | Garanta `dedup.enabled: true`; reduza `hash-prefix-chars` se as cópias diferirem só no final. |
| Chunks diferentes sumindo do resultado. | Dedup agressivo demais. | Aumente `hash-prefix-chars`. |
| Rerank deixa o resultado vazio. | `min-score` alto demais ou `max-content-chars` curto demais (a resposta está além do trecho que o LLM leu). | Reduza `min-score`; aumente `max-content-chars`. |
| Rerank ignora documentos (resposta cortada). | `rerank-max-tokens` insuficiente para pontuar todos os candidatos. | Aumente `auxiliary.rerank-max-tokens`. Um documento sem nota é descartado. |
| Chat responde "não encontrei" com frequência. | Filtragem rigorosa + `allow-empty: false`. | Revise limiar/`min-score`; ou habilite `allow-empty` se respostas sem base forem aceitáveis. |
| Buscas MCP lentas/caras. | Portão escalando demais. | Veja `rag.agentic.stage{stage=rewrite,skipped=false}`. Reduza `confident-score`; desligue `use-multi-query`/`use-rerank`. |
| Cache MCP com taxa de acerto baixa. | Consultas variadas ou TTL curto. | Aumente `ttl-seconds`. Lembre que importações invalidam o cache do store inteiro. |
| Filtro rejeitado no Redis. | Campo não indexado. | Adicione o campo em `app.rag.redis.stores[].metadata-fields` ou use `describeRagFilterSchema` para ver os campos válidos. |

---

## 13. Mapa do código

| Arquivo | Responsabilidade |
|---|---|
| `config/rag/AgenticRetrievalProperties.java` | Binding de `app.rag.agentic.*`. |
| `rag/retrieval/AgenticRetrievalConfig.java` | Cria os beans das etapas (condicionais aos flags `enabled`) e aplica o modelo auxiliar. |
| `rag/retrieval/AgenticRetrievalPipeline.java` | Orquestrador: perfis DEFAULT e MCP, portão adaptativo, busca paralela, cache, métricas, advisor do chat. |
| `rag/retrieval/RetrievalProfile.java` | Enum `DEFAULT` / `MCP`. |
| `rag/retrieval/RewriteAndExpandQueryExpander.java` | Rewrite + multi-query em uma única chamada de LLM. |
| `rag/retrieval/RedisMcpResultCache.java` | Cache dos resultados MCP no Redis, com TTL e invalidação por store. |
| `rag/retrieval/postprocess/ContentHashDedupPostProcessor.java` | Deduplicação por prefixo de conteúdo normalizado. |
| `rag/retrieval/postprocess/LlmRelevanceFilterPostProcessor.java` | Rerank/filtro de relevância em lote via LLM. |
| `rag/filter/*` | Modelo de filtro (`SearchFilter`), validação por store, `ValidatedFilter`, schema para o MCP. |
| `rag/mcp/RagSearchMcpTools.java` | Ferramentas MCP `searchRagDocuments` e `describeRagFilterSchema`, trimming da resposta. |
| `chat/service/ChatService.java` | Anexa o `RetrievalAugmentationAdvisor` do pipeline ao chat quando RAG está ativo. |
| `rag/service/DocumentManagementService.java` | `semanticSearch(...)` e invalidação do cache ao adicionar/remover documentos. |

### Componentes do Spring AI utilizados

| Componente | Família | Uso |
|---|---|---|
| `RewriteQueryTransformer` | Pré-recuperação / transformação | Reescrita da consulta. |
| `MultiQueryExpander` | Pré-recuperação / expansão | Geração de variações. |
| `VectorStoreDocumentRetriever` | Recuperação | Busca vetorial com topK, limiar e filtro. |
| `ConcatenationDocumentJoiner` | Recuperação / junção | Une resultados, remove ids repetidos, ordena por score. |
| `DocumentPostProcessor` | Pós-recuperação | Interface implementada pelo dedup e pelo rerank. |
| `ContextualQueryAugmenter` | Geração / aumento | Monta o prompt com o contexto; trata contexto vazio. |
| `RetrievalAugmentationAdvisor` | Advisor | Encadeia tudo isso no `ChatClient` do chat. |
