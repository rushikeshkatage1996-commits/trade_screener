# Trade Screener — Current Implementation

_Last reviewed: 1 January 2027, on branch `trade-screener-muse` (based on `master` at commit `c960ee0`, "Added changes for the kafka")._

## 1. What the application does

Trade Screener is a Spring Boot backend that:

1. Accepts an Excel file containing screened stocks and stores the rows in MySQL.
2. For the symbols in an uploaded file, fetches corporate announcements from NSE for a date range.
3. Downloads each announcement PDF and sends it to a separate PDF-to-Markdown service.
4. Splits the extracted text into chunks and publishes the chunks to Kafka.
5. Consumes the chunks in parallel, summarises each chunk with an Ollama-hosted LLM, stitches the chunk summaries back together, and stores one summary per announcement document in MySQL.
6. Exports stored summaries for the symbols in an uploaded file as a downloadable CSV.

There is no frontend in this repository. A separate `screener-ui` repository exists, but it is not part of this codebase.

## 2. Technology stack

| Area | Current choice |
|---|---|
| Language | Java 17 |
| Framework | Spring Boot 4.1.1 (`spring-boot-starter-webmvc`) |
| Build | Maven (wrapper included: `mvnw`) |
| Database | MySQL via Spring Data JPA / Hibernate |
| Messaging | Apache Kafka via Spring Kafka (String keys and values) |
| Excel parsing | Apache POI (`poi-ooxml` 5.2.3), `.xlsx` only (`XSSFWorkbook`) |
| JSON | Jackson (`jackson-databind`) |
| Boilerplate | Lombok |
| LLM | Ollama HTTP API, model configured as `gemma4:12b` |
| PDF conversion | External HTTP service (`pdf-md-service`), not in this repo |
| Container | Multi-stage Dockerfile (Temurin 17 JDK build, Temurin 17 JRE runtime) |
| Server port | 8081 |

## 3. End-to-end flow

```mermaid
flowchart TD
    A[Upload Excel<br/>POST /screener/upload] --> B[(MySQL: Stock_Data)]
    C[Process announcements<br/>POST /screener/process-announcements] --> D[Read symbols for fileName from MySQL]
    D --> E[NSE corporate-announcements API]
    E --> F{Ignored phrase<br/>or already summarised?}
    F -- yes --> G[Skip]
    F -- no --> H[Download announcement PDF]
    H --> I[pdf-md-service:8085/convert]
    I --> J[Split Markdown into 6,000-char chunks]
    J --> K[Kafka topic: stock-pdf-chunks<br/>least-loaded of 4 partitions]
    K --> L[KafkaConsumer<br/>concurrency 4, group ollama-processor-group]
    L --> M[Ollama /api/generate<br/>one endpoint per partition]
    M --> N[In-memory chunk assembly]
    N --> O[(MySQL: announcement_summaries)]
    P[Export CSV<br/>GET /screener/announcements/summaries/export] --> O
```

## 4. REST API

All controllers use `@CrossOrigin(origins = "*")`. There is currently no authentication or authorisation on any endpoint.

### 4.1 `POST /screener/upload`

Uploads and stores a stock screener Excel file.

- Request: `multipart/form-data` with a `file` part (max 10 MB per file/request).
- The workbook's first sheet is read. Row 1 is treated as a header and skipped.
- Columns are read **by fixed position**, not by header name:

  | Column index | Field | Type |
  |---|---|---|
  | 0 | Sr No | Integer |
  | 1 | Stock Name | String |
  | 2 | Symbol | String |
  | 3 | Close Price | BigDecimal |
  | 4 | Percent Change | BigDecimal |
  | 5 | Volume | Long |

- Numeric strings are cleaned by removing commas, `%` signs and surrounding spaces; empty or `-` values become `0`.
- Reading stops at the first row whose first cell is blank.
- If a file with the same original filename was already uploaded, the upload is rejected.
- Each row is saved with `lastUpdated = now` and `uploadedFileName = <original filename>`.
- Responses: `200` with a success message; `400` if the file is empty; `500` with the exception message on any processing error (including duplicate filename).

Implementation: `ScreenerController.uploadExcelFile` → `StockDataService.processAndSaveExcel`.

### 4.2 `POST /screener/process-announcements`

Fetches NSE announcements for every symbol stored under a previously uploaded filename, converts the PDFs, and publishes text chunks to Kafka.

- Request body (JSON):

  ```json
  {
    "fileName": "screener-results.xlsx",
    "fromDate": "01-12-2026",
    "toDate": "31-12-2026"
  }
  ```

  Dates are passed through to NSE as `dd-MM-yyyy` strings (per the DTO comment); they are not parsed or validated in this service.

- Behaviour is **synchronous**: the HTTP request does not return until every stock, announcement, PDF download, conversion and Kafka publish attempt has finished, even though the success message says processing was "initiated".
- If no stock rows exist for `fileName`, a `RuntimeException` is thrown and the endpoint returns `500`.
- Per-symbol and per-announcement failures are logged and skipped; they do not fail the whole request.

Implementation: `AnnouncementController.processAnnouncements` → `AnnouncementService.processAnnouncements`.

### 4.3 `GET /screener/announcements/summaries/export?filename=<uploaded-file-name>`

Exports announcement summaries as CSV.

- Looks up stock rows by `uploadedFileName`; returns `404` if none exist.
- Collects the distinct symbols, fetches all summaries for those symbols, and generates CSV with header `Id,Symbol,Document_Id,Total_Chunks,Summary_Text`.
- Newlines inside fields are replaced with spaces; fields containing commas, double quotes or single quotes are quoted, with internal double quotes doubled.
- The download filename is the uploaded filename with its extension replaced by `.csv`.
- If stocks exist but no summaries have been stored yet, the CSV contains only the header row.

Implementation: `ScreenerController.exportSummariesToCsv` → `StockDataService.exportDataByFilename`.

### 4.4 `GET /test/hello`

Returns the plain text `Hello World AutoDeployment!`. This is a deployment smoke-test endpoint (`TestController`).

## 5. Announcement processing (`AnnouncementService`)

1. Loads all `StockData` rows for the given filename.
2. Initialises an NSE session: `GET https://www.nseindia.com` with browser-like headers, captures `Set-Cookie` values, and replays them as a `Cookie` header on API calls. Waits 1 second after this step. If session setup fails, processing continues anyway with a warning log.
3. For each symbol, calls:

   ```text
   GET https://www.nseindia.com/api/corporate-announcements
       ?index=equities&from_date=<fromDate>&to_date=<toDate>&symbol=<symbol>&reqXbrl=false
   ```

4. For each announcement in the returned JSON array:
   - **Keyword filter:** if the `desc` field contains any phrase from `screener.ignore.phrases` (currently `Copy of Newspaper Publication` and `Spurt in Volume`, case-insensitive), the announcement is skipped.
   - **Attachment check:** announcements without an `http...` `attchmntFile` URL are ignored.
   - **Idempotency check:** if a summary already exists with `documentId` equal to the attachment URL, the announcement is skipped. Note this only detects documents that were *fully* processed and saved; a document whose chunks were published but not yet assembled will be processed again.
5. Downloads the PDF bytes using the NSE session headers.
6. Sends the PDF as multipart form data (`file` part, filename `<symbol>.pdf`) to `POST http://pdf-md-service:8085/convert` and reads the `markdown` field from the JSON response. Empty or failed conversions are logged and skipped.
7. Splits the Markdown text into chunks of **6,000 characters** (`CHUNK_SIZE`).
8. Chooses a Kafka partition using a least-loaded strategy: an in-memory `AtomicIntegerArray` of 4 counters tracks how many chunks have been assigned to each partition (0–3) since application startup, and the whole document is routed to the partition with the lowest count. The counters are never reset, so balancing is based on lifetime totals for the running process.
9. Publishes one Kafka message per chunk (see §7) with the symbol as the message key, logging success (partition/offset) or failure asynchronously via `whenComplete`.

## 6. Kafka consumer and LLM summarisation (`KafkaConsumer`)

- Listens on topic `${kafka.topic.pdf-chunks}` (`stock-pdf-chunks`) with consumer group `ollama-processor-group` and `concurrency = "4"`, so up to four listener threads process partitions in parallel.
- Each message is parsed as JSON (schema in §7).
- The Ollama endpoint is selected by partition: `ollamaUrls[partition % ollamaUrls.size()]`, where the URL list comes from `ollama.urls` (comma-separated; `/api/generate` is appended to each). This pins each partition to a fixed Ollama instance.
- Prompt sent to Ollama:

  ```text
  Summarize the following text concisely, highlighting key points and important
  information. Provide the summary as pure plain text in paragraph format.
  Do NOT use any Markdown, bullet points, asterisks, hashes, or special
  formatting:

  <chunk text>
  ```

- Ollama request options: `model` from `ollama.model` (default `gemma4:12b`), `stream: false`, `temperature` 0.7, `top_k` 40, `top_p` 0.95, `num_ctx` 8192. An `ngrok-skip-browser-warning: true` header is sent, which indicates the configured Ollama endpoints are exposed through ngrok tunnels.
- Chunk summaries and original chunk texts are accumulated in two in-memory `ConcurrentHashMap`s keyed by `documentId`, then by chunk number.
- When the number of received chunk summaries equals `totalChunks`, summaries are concatenated in chunk order (separated by blank lines) and saved as one `AnnouncementSummary` row. The in-memory entries are then removed.
  - The concatenated original text is also built, but it is **not persisted or used** — only the summary is saved.
  - Assembly state is memory-only: if the application restarts mid-document, partial chunk state is lost and the document will not be saved unless its chunks are consumed again.
- All exceptions during consumption are caught and logged; there is no dead-letter topic, retry policy, or explicit acknowledgement configuration in the code.

### Kafka configuration (`KafkaConfig`)

- Producer and consumer both use String serializers/deserializers.
- Consumer: `auto-offset-reset=earliest`, `max-poll-records` from `spring.kafka.consumer.max-poll-records` (5), and `max-poll-interval-ms` from `spring.kafka.consumer.properties.max.poll.interval.ms` (900000 ms / 15 minutes), sized for slow LLM calls.
- Bootstrap servers come from `spring.kafka.bootstrap-servers` (currently `kafka-broker:9092`, a Docker-network hostname).
- The design assumes the topic has exactly **4 partitions**; this is hardcoded in the producer's partition-load array and matches the consumer concurrency.

## 7. Kafka message format

Topic: `stock-pdf-chunks` · Key: stock symbol · Value: JSON string

```json
{
  "symbol": "RELIANCE",
  "documentId": "https://www.nseindia.com/.../announcement.pdf",
  "chunkNumber": 1,
  "totalChunks": 7,
  "partition": 2,
  "text": "<up to 6,000 characters of Markdown>"
}
```

`documentId` is the NSE attachment URL and acts as the unique identifier of an announcement document throughout the pipeline.

## 8. Data model

Schema is managed by Hibernate with `spring.jpa.hibernate.ddl-auto=update`; there are no migration scripts.

### `Stock_Data` (entity `StockData`)

| Column | Type | Notes |
|---|---|---|
| `Stock_Id` | Integer, PK, identity | Generated |
| `Sr_No` | Integer | From Excel column 0 |
| `Stock_Name` | String | |
| `Symbol` | String | Used for NSE lookups and summary matching |
| `Close_Price` | BigDecimal | |
| `Percent_Change` | BigDecimal | |
| `Volume` | Long | |
| `last_updated` | LocalDateTime | Set at upload time |
| `uploaded_file_name` | String | Original Excel filename; groups an upload batch |

Repository (`StockDataRepository`): `existsByUploadedFileName`, `findByUploadedFileName`, plus standard `JpaRepository` methods.

### `announcement_summaries` (entity `AnnouncementSummary`)

| Column | Type | Notes |
|---|---|---|
| `id` | Long, PK, identity | Generated |
| `symbol` | String | |
| `document_id` | String (length 1000) | NSE attachment URL; used for idempotency checks |
| `total_chunks` | int | Number of 6,000-char chunks the document was split into |
| `summary_text` | LONGTEXT | Concatenated per-chunk LLM summaries |

Repository (`AnnouncementSummaryRepository`): `existsByDocumentId`, `findBySymbolIn`, plus standard `JpaRepository` methods.

There are no foreign keys or JPA relationships between the two tables; they are linked only by the `symbol` string and, indirectly, by the uploaded filename.

## 9. Configuration (`application.properties`)

| Property | Current value / meaning |
|---|---|
| `spring.application.name` | `screener` |
| `server.port` | `8081` |
| `spring.datasource.url` | From `DB_URL` env var; default MySQL at `mysql-server:3306/trading_db`, `createDatabaseIfNotExist=true`, SSL disabled |
| `spring.datasource.username` / `password` | From `DB_USERNAME` (default `root`) and `DB_PASSWORD` (required, no default) env vars; on Kubernetes these come from a ConfigMap/Secret (see `k8s/`) |
| `spring.jpa.hibernate.ddl-auto` | `update` |
| `spring.jpa.show-sql` | `true`, with formatted SQL |
| `spring.servlet.multipart.max-file-size` / `max-request-size` | `10MB` |
| `spring.kafka.bootstrap-servers` | From `KAFKA_BOOTSTRAP_SERVERS` env var; default `kafka-broker:9092` |
| `kafka.topic.pdf-chunks` | `stock-pdf-chunks` |
| `spring.kafka.consumer.max-poll-records` | `5` |
| `spring.kafka.consumer.properties.max.poll.interval.ms` | `900000` |
| `ollama.model` | `gemma4:12b` |
| `ollama.temperature` / `top-k` / `top-p` | `0.7` / `40` / `0.95` |
| `ollama.urls` | From `OLLAMA_URLS` env var; comma-separated list of Ollama base URLs |
| `screener.ignore.phrases` | `Copy of Newspaper Publication,Spurt in Volume` |
| `logging.file.name` | `logs/screener.log`, daily rolling, 10 MB per file, 30 days retained |

Hostnames `mysql-server`, `kafka-broker` and `pdf-md-service` assume the app runs on a Docker network alongside those services.

## 10. Build and deployment

- Build: `./mvnw package` (the Dockerfile uses `-DskipTests`).
- Dockerfile: two-stage build — Temurin 17 JDK downloads dependencies (`dependency:go-offline`), builds the JAR; Temurin 17 JRE runs `java -jar app.jar` and exposes port 8081.
- `docker-compose.yml` defines a single `api` service using a prebuilt `screener_image:latest` image and maps `8081:8081`. It does **not** define the MySQL, Kafka, PDF-conversion or Ollama services the application depends on, so those must be provided by an external Docker network/compose setup.

## 11. Known limitations and gaps in the current implementation

- **No security:** no authentication/authorisation; CORS allows all origins (`*`).
- **Previously committed secret:** a MySQL password was committed in `application.properties` in this public repository. Configuration now comes from environment variables (Kubernetes Secret/ConfigMap, see `k8s/`), but the exposed password must still be rotated because it remains in Git history.
- **Synchronous announcement processing:** `POST /screener/process-announcements` blocks until all downloads/conversions/publishes finish; there is no async execution, job status, or progress reporting.
- **Memory-only chunk assembly:** partial documents are lost on restart; there is no persistence of individual chunk summaries, no timeout/cleanup for documents that never complete, and duplicate chunk deliveries simply overwrite map entries.
- **No delivery guarantees configured:** no producer acknowledgement/idempotence settings, no consumer error handler, retry, or dead-letter topic; consumer exceptions are swallowed after logging.
- **Hardcoded topology assumptions:** exactly 4 Kafka partitions and partition-to-Ollama pinning. (The PDF service URL is configurable via `PDF_MD_SERVICE_URL`.)
- **Excel format assumptions:** fixed column positions, first sheet only, reading stops at the first blank first-column cell, and duplicate detection is by filename only.
- **Unused code:** `SummaryRetrievalService` (find summaries by symbols from an uploaded Excel file) is implemented but not exposed by any controller. `ScreenerController` also has an unused `summaryRepository` field and several unused imports.
- **Original text discarded:** the consumer rebuilds the full original document text but never stores or returns it.
- **Testing:** the only test is `ScreenerApplicationTests.contextLoads`, a Spring context smoke test. There are no unit or integration tests for controllers, services, Excel parsing, Kafka flow, or CSV export.
- **No README or API documentation** in the repository (this file is the first implementation document).

## 12. Project structure

```text
trade_screener/
├── Dockerfile
├── docker-compose.yml
├── pom.xml
├── mvnw / mvnw.cmd
└── src/
    ├── main/
    │   ├── java/com/trading/screener/
    │   │   ├── ScreenerApplication.java
    │   │   ├── config/
    │   │   │   └── KafkaConfig.java
    │   │   ├── controller/
    │   │   │   ├── AnnouncementController.java
    │   │   │   ├── ScreenerController.java
    │   │   │   └── TestController.java
    │   │   ├── dto/
    │   │   │   ├── AnnouncementRequestDto.java
    │   │   │   └── StockDataDto.java
    │   │   ├── entity/
    │   │   │   ├── AnnouncementSummary.java
    │   │   │   └── StockData.java
    │   │   ├── repository/
    │   │   │   ├── AnnouncementSummaryRepository.java
    │   │   │   └── StockDataRepository.java
    │   │   └── service/
    │   │       ├── AnnouncementService.java
    │   │       ├── KafkaConsumer.java
    │   │       ├── StockDataService.java
    │   │       └── SummaryRetrievalService.java
    │   └── resources/
    │       └── application.properties
    └── test/java/com/trading/screener/
        └── ScreenerApplicationTests.java
```
