# RAG Agêntica: o que mudou em relação à arquitetura antiga

Este documento explica, de forma simples, **o que é a nova arquitetura de RAG Agêntica** implementada no projeto, **por que ela existe** e **o que ela melhora** em relação à versão anterior (o "RAG simples" ou "RAG ingênuo").

Não é necessário conhecimento avançado de IA para entender este documento — ele foi escrito para qualquer pessoa do time entender o "antes e depois".

---

## 1. O que é RAG, rapidinho

RAG (*Retrieval-Augmented Generation*) é a técnica que permite que o chat do projeto responda com base nos **documentos que você importou** (arquivos, páginas do Confluence, board do Monday, repositórios do GitHub, etc.), em vez de depender só do conhecimento genérico do modelo de IA.

O fluxo básico sempre foi:

1. O usuário faz uma pergunta.
2. O sistema busca, no banco de vetores (vector store), os trechos de documento mais parecidos com a pergunta.
3. Esses trechos são inseridos no contexto enviado à IA.
4. A IA responde usando esse contexto como base.

A diferença entre a arquitetura **antiga** e a **agêntica** está em **como o passo 2 é feito**.

---

## 2. Como funcionava antes (RAG simples)

Na versão anterior, a busca era feita em uma única etapa, direta e sem nenhum tipo de "inteligência" adicional:

```mermaid
flowchart LR
    A[Pergunta do usuário] --> B[Busca vetorial direta<br/>na pergunta original]
    B --> C[Top-K documentos<br/>mais parecidos]
    C --> D[Resposta da IA<br/>usando esses documentos]
```

Ou seja: a pergunta do usuário era usada **exatamente como foi digitada** para buscar no vector store, e os primeiros resultados encontrados iam direto para o contexto da resposta.

### Limitações dessa abordagem

- **Pergunta mal formulada = busca ruim.** Se o usuário escreve de forma vaga, incompleta ou com gírias/abreviações, a busca por similaridade pode não encontrar os trechos certos, mesmo que eles existam na base.
- **Duplicatas não eram tratadas.** Se o mesmo conteúdo estava indexado duas vezes (por exemplo, importado do GitHub e também via upload manual), os dois apareciam no resultado, ocupando espaço no contexto sem agregar informação nova.
- **Sem filtro de relevância.** Todo resultado acima do "top-K" ia para o contexto, mesmo que fosse apenas parecido no vocabulário, mas pouco útil para responder à pergunta.
- **Uma única tentativa de busca.** Não havia a possibilidade de buscar por diferentes formulações da mesma pergunta para aumentar a chance de encontrar o trecho certo.

Essa abordagem funciona bem para casos simples, mas cai de qualidade quando a base de documentos cresce ou quando as perguntas dos usuários são mais abertas.

---

## 3. Como funciona agora (RAG Agêntica)

A nova arquitetura transforma essa única etapa de busca em um **pipeline de várias etapas**, cada uma responsável por melhorar um aspecto específico do resultado. É chamada de "agêntica" porque algumas etapas usam a própria IA como uma pequena "agente auxiliar" para preparar e refinar a busca antes de responder.

```mermaid
flowchart TD
    A[Pergunta do usuário] --> B["1. Reescrita da pergunta<br/>(Query Rewrite)"]
    B --> C{"2. Expansão em<br/>múltiplas perguntas?<br/>(opcional)"}
    C -->|desligado| E["3. Busca vetorial"]
    C -->|ligado| D["Gera N variações<br/>da pergunta"]
    D --> E
    E --> F["4. Junta e ordena<br/>os resultados"]
    F --> G["5. Remove duplicatas<br/>por conteúdo"]
    G --> H{"6. Reclassificação<br/>por relevância?<br/>(opcional)"}
    H -->|desligado| I[Contexto final]
    H -->|ligado| J["IA avalia relevância<br/>de cada trecho"]
    J --> I
    I --> K[Resposta da IA<br/>usando o contexto]
```

Todo esse pipeline vive em uma única classe compartilhada (`AgenticRetrievalPipeline`), reutilizada tanto pelo **chat** quanto pela **ferramenta de busca `searchRagDocuments`** disponibilizada via MCP para outros agentes de IA. Isso garante que a qualidade da busca seja a mesma nos dois lugares.

### Explicando cada etapa

#### 1. Reescrita da pergunta (Query Rewrite)
Antes de buscar, a própria IA reformula a pergunta do usuário para uma versão mais clara e mais "amigável" para busca por similaridade — corrigindo ambiguidades, completando contexto implícito e removendo ruído da frase original.

> **Exemplo:** "e o tal do redis, dá pra configurar como vetor?" vira algo como "Como configurar o Redis como vector store?"

Essa etapa roda **por padrão em toda busca**, pois é uma chamada de IA barata e traz ganho consistente de qualidade.

#### 2. Expansão em múltiplas perguntas (Multi-Query Expansion)
Opcionalmente, o sistema pode gerar **várias variações** da pergunta original (por exemplo, 3 formulações diferentes) e buscar por todas elas ao mesmo tempo. Isso aumenta a chance de encontrar documentos relevantes que usam um vocabulário diferente do da pergunta original.

Essa etapa custa **1 chamada de IA** (que gera as N variações de uma vez, não uma chamada por variação) mais N buscas vetoriais adicionais. Vem **desligada por padrão**, porque multiplica o número de buscas — fica disponível para quando a qualidade da busca precisar de um reforço extra.

#### 3. Busca vetorial
É a mesma busca por similaridade de sempre — só que agora pode rodar uma vez (pergunta reescrita) ou várias vezes (se a expansão estiver ligada), sempre contra o vector store selecionado (Simple, pgvector ou Redis).

#### 4. Junção e ordenação dos resultados
Quando existe mais de uma busca (por causa da expansão), os resultados de todas elas são combinados em uma única lista, já removendo duplicatas exatas (mesmo ID de documento) e ordenando por pontuação de similaridade.

#### 5. Remoção de duplicatas por conteúdo
Diferente da deduplicação por ID do passo anterior, esta etapa compara o **conteúdo** dos trechos. Assim, ela detecta duplicatas "quase idênticas" que têm IDs diferentes — por exemplo, o mesmo texto importado duas vezes de fontes diferentes, ou trechos que se sobrepõem por causa do jeito como o documento foi dividido em pedaços (chunking). Essa etapa não usa IA, é uma comparação local e rápida, por isso fica **sempre ligada**.

#### 6. Reclassificação por relevância (LLM Rerank)
Opcionalmente, a IA avalia, em **uma única chamada** (não uma por documento, para não ficar lento nem caro), o quão relevante cada trecho encontrado realmente é para a pergunta, atribuindo uma nota de 0 a 1. Só passam os trechos com nota igual ou acima do mínimo configurado.

Essa etapa vem **desligada por padrão** pelo mesmo motivo da expansão: adiciona uma chamada de IA a mais por busca.

#### Contexto final
Depois de todas as etapas ativas, o resultado final é injetado no prompt da IA (no caso do chat) ou devolvido como lista de resultados (no caso da ferramenta `searchRagDocuments`).

---

## 4. Comparação lado a lado

| Aspecto | RAG Simples (antigo) | RAG Agêntico (atual) |
|---|---|---|
| Como a pergunta é usada na busca | Exatamente como o usuário digitou | Reescrita pela IA antes de buscar |
| Número de buscas por pergunta | Sempre 1 | 1 (padrão) ou várias, se a expansão estiver ligada |
| Duplicatas de conteúdo | Não tratadas | Removidas automaticamente (sem custo de IA) |
| Filtro de relevância além da similaridade | Não existe | Disponível via reclassificação por IA (opcional) |
| Reuso entre chat e ferramenta MCP | Implementações separadas | Pipeline único e compartilhado |
| Nível de customização | Fixo | Cada etapa pode ser ligada/desligada via configuração |

---

## 5. Onde essa arquitetura é usada

O mesmo pipeline (`AgenticRetrievalPipeline`) atende dois pontos de entrada do sistema:

- **Chat da aplicação** — quando o usuário ativa "usar RAG" na conversa, o pipeline monta um "advisor" que enriquece a pergunta com contexto antes de a IA responder.
- **Ferramenta `searchRagDocuments` (MCP)** — permite que **outros agentes de IA** (fora deste projeto) façam buscas na base de documentos com a mesma qualidade de busca usada no chat.

Ter um único pipeline compartilhado evita que as duas portas de entrada tenham comportamentos de busca diferentes — o que antes não era garantido, já que cada uma tinha sua própria lógica de busca. A ferramenta MCP usa um perfil de configuração próprio, mais econômico — veja a [seção 7](#7-perfil-específico-da-ferramenta-searchragdocuments-mcp).

---

## 6. Cada etapa pode ser ligada ou desligada

Todas as etapas "agênticas" são configuráveis em `application.yaml`, sob `app.rag.agentic`, permitindo balancear **qualidade da busca** contra **custo e velocidade**, conforme a necessidade:

| Etapa | Ligada por padrão? | Usa IA? |
|---|---|---|
| Reescrita da pergunta | Sim | Sim (1 chamada) |
| Expansão em múltiplas perguntas | Não | Sim (1 chamada, gera N variações) |
| Remoção de duplicatas por conteúdo | Sim | Não |
| Reclassificação por relevância | Não | Sim (1 chamada batelada) |
| Responder mesmo sem contexto relevante encontrado | Não (chat avisa o usuário) | — |

A ideia por trás dos valores padrão é simples: manter ligado o que **sempre** melhora a qualidade sem custo relevante (reescrita e deduplicação), e deixar desligado o que **pode** melhorar a qualidade mas tem um custo adicional por chamada (expansão e reclassificação) — especialmente importante porque a ferramenta `searchRagDocuments` pode ser chamada várias vezes seguidas dentro do raciocínio de outro agente de IA.

---

## 7. Perfil específico da ferramenta `searchRagDocuments` (MCP)

Quem chama essa ferramenta é **outro agente de IA**, não uma pessoa: ele já costuma escrever perguntas objetivas, pode chamar a ferramenta várias vezes seguidas dentro do próprio raciocínio, e paga em tokens tudo que a ferramenta devolve. Por isso essa ferramenta usa um **perfil próprio** (`app.rag.agentic.profiles.mcp`) em cima do mesmo pipeline, com duas ideias a mais além do que já foi descrito:

**Busca adaptativa** — antes de gastar qualquer chamada de IA, a ferramenta faz a busca vetorial com a pergunta exatamente como o agente mandou. Se o resultado já vem com boa pontuação de similaridade (`adaptive.confident-score`, padrão 0.75) e pelo menos `adaptive.min-hits` resultado, a busca **para por aí** — zero chamadas de IA. Só quando esse resultado não parece bom o suficiente é que a reescrita (e a expansão, se ligada) entram em ação, e o resultado da pergunta reescrita é **somado** ao resultado da busca original, não o substitui.

**Resposta enxuta** — como quem lê a resposta é outro modelo, ela é limitada por: um score mínimo padrão mais alto (`default-similarity-threshold`, 0.5, em vez de aceitar qualquer resultado), um limite de caracteres por trecho e para a resposta inteira (`max-content-chars` / `max-total-chars`), e uma lista fixa de metadados devolvidos (`metadata-keys`) em vez de todos os metadados do documento.

**Cache** — como o mesmo agente pode repetir a mesma pergunta dentro do próprio loop, o resultado final de cada busca (por store + pergunta + parâmetros) fica em cache por um tempo curto (`app.rag.agentic.cache`, 10 minutos por padrão). O cache usa o **próprio Redis já configurado na aplicação** (a mesma conexão usada pela memória de conversa do chat), não um cache em memória local — então sobrevive a reinícios da aplicação e, com mais de uma instância rodando, é compartilhado entre elas. Uma falha no Redis nunca trava a busca: o cache é ignorado nesse caso e a busca segue normalmente. O cache de uma base é limpo automaticamente sempre que documentos são importados ou removidos dela.

O chat da aplicação e o painel de busca do admin **não usam** esse perfil — continuam com o comportamento padrão descrito nas seções anteriores.

---

## 8. Resumo

A migração do RAG simples para o RAG Agêntico troca uma busca "de tiro único" por um **pipeline de etapas configuráveis**, cada uma resolvendo um problema específico da abordagem antiga:

- Perguntas mal formuladas → **reescrita automática**
- Cobertura limitada de vocabulário → **expansão em múltiplas perguntas** (opcional)
- Conteúdo duplicado no contexto → **deduplicação automática**
- Resultados pouco relevantes → **reclassificação por IA** (opcional)
- Comportamento inconsistente entre chat e integrações externas → **pipeline único e compartilhado**

O resultado é uma busca mais robusta e mais fácil de ajustar, sem abrir mão do controle sobre custo e desempenho.
