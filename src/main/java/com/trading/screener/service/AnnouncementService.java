package com.trading.screener.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.trading.screener.entity.StockData;
import com.trading.screener.repository.StockDataRepository;
import com.trading.screener.repository.AnnouncementSummaryRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.*;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Service;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.RestTemplate;

import java.net.URI;
import java.util.List;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.stream.Collectors;

@Service
public class AnnouncementService {

    private static final Logger log = LoggerFactory.getLogger(AnnouncementService.class);

    @Autowired
    private StockDataRepository stockDataRepository;

    @Autowired
    private AnnouncementSummaryRepository summaryRepository;

    @Autowired
    private KafkaTemplate<String, String> kafkaTemplate;

    @Value("${kafka.topic.pdf-chunks}")
    private String kafkaTopic;

    @Value("${pdf-md-service.url:http://pdf-md-service:8085/convert}")
    private String pdfMdServiceUrl;

    @Value("${screener.ignore.phrases:Copy of Newspaper Publication,Spurt in Volume}")
    private List<String> ignorePhrases;

    private final RestTemplate restTemplate = new RestTemplate();
    private final ObjectMapper objectMapper = new ObjectMapper();
    private static final int CHUNK_SIZE = 6000;

    // Tracks chunk loads for Partitions 0, 1, 2, and 3 (must match the topic's partition count)
    private final AtomicIntegerArray partitionLoads = new AtomicIntegerArray(4);

    public void processAnnouncements(String fileName, String fromDate, String toDate) {
        List<StockData> stocks = stockDataRepository.findByUploadedFileName(fileName);

        if (stocks.isEmpty()) {
            throw new RuntimeException("No records found for file: " + fileName);
        }

        log.info("Processing announcements for file {} ({} stocks, {} to {})", fileName, stocks.size(), fromDate, toDate);

        HttpHeaders htmlHeaders = new HttpHeaders();
        htmlHeaders.set("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36");
        htmlHeaders.set("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,image/apng,*/*;q=0.8");
        htmlHeaders.set("Accept-Language", "en-US,en;q=0.9");

        HttpHeaders apiHeaders = new HttpHeaders();
        apiHeaders.set("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36");
        apiHeaders.set("Accept", "application/json, text/javascript, */*; q=0.01");
        apiHeaders.set("Accept-Language", "en-US,en;q=0.9");
        apiHeaders.set("Referer", "https://www.nseindia.com/");

        try {
            ResponseEntity<String> initialResponse = restTemplate.exchange("https://www.nseindia.com", HttpMethod.GET, new HttpEntity<>(htmlHeaders), String.class);
            List<String> setCookies = initialResponse.getHeaders().get(HttpHeaders.SET_COOKIE);

            if (setCookies != null && !setCookies.isEmpty()) {
                String cookieHeaderStr = setCookies.stream()
                        .map(cookie -> cookie.split(";")[0])
                        .collect(Collectors.joining("; "));
                apiHeaders.set(HttpHeaders.COOKIE, cookieHeaderStr);
            }
            Thread.sleep(1000);
        } catch (Exception e) {
            log.warn("Failed to initialize NSE session: {}", e.getMessage());
        }

        for (StockData stock : stocks) {
            String symbol = stock.getSymbol();
            String url = String.format(
                    "https://www.nseindia.com/api/corporate-announcements?index=equities&from_date=%s&to_date=%s&symbol=%s&reqXbrl=false",
                    fromDate, toDate, symbol
            );

            try {
                ResponseEntity<String> response = restTemplate.exchange(url, HttpMethod.GET, new HttpEntity<>(apiHeaders), String.class);
                JsonNode root = objectMapper.readTree(response.getBody());

                if (root.isArray()) {
                    for (JsonNode announcement : root) {

                        // 1. DYNAMIC KEYWORD FILTER CHECK
                        String description = announcement.path("desc").asText("").toLowerCase();
                        boolean shouldSkip = false;

                        if (ignorePhrases != null) {
                            for (String phrase : ignorePhrases) {
                                if (!phrase.trim().isEmpty() && description.contains(phrase.trim().toLowerCase())) {
                                    log.info("SKIPPING ANNOUNCEMENT: {} | Matched filter: '{}'", symbol, phrase.trim());
                                    shouldSkip = true;
                                    break;
                                }
                            }
                        }

                        if (shouldSkip) {
                            continue; // Move to the next announcement
                        }

                        String attachmentUrl = announcement.path("attchmntFile").asText(null);

                        if (attachmentUrl != null && attachmentUrl.startsWith("http")) {

                            // 2. IDEMPOTENCY CHECK
                            if (summaryRepository.existsByDocumentId(attachmentUrl)) {
                                log.info("SKIPPING DOWNLOAD: {} | Already completely processed in DB -> {}", symbol, attachmentUrl);
                                continue;
                            }

                            processAndPublishAttachment(symbol, attachmentUrl, apiHeaders);
                        }
                    }
                }
            } catch (Exception e) {
                log.error("Failed to fetch announcements for {}: {}", symbol, e.getMessage(), e);
            }
        }

        log.info("Finished processing announcements for file {}", fileName);
    }

    private void processAndPublishAttachment(String symbol, String pdfUrl, HttpHeaders nseHeaders) {
        try {
            RequestEntity<Void> request = RequestEntity.get(URI.create(pdfUrl)).headers(nseHeaders).build();
            ResponseEntity<byte[]> pdfResponse = restTemplate.exchange(request, byte[].class);
            byte[] pdfBytes = pdfResponse.getBody();

            if (pdfBytes == null || pdfBytes.length == 0) {
                log.warn("Empty PDF received for {} from {}", symbol, pdfUrl);
                return;
            }

            HttpHeaders pythonHeaders = new HttpHeaders();
            pythonHeaders.setContentType(MediaType.MULTIPART_FORM_DATA);

            ByteArrayResource pdfResource = new ByteArrayResource(pdfBytes) {
                @Override
                public String getFilename() {
                    return symbol + ".pdf";
                }
            };

            MultiValueMap<String, Object> body = new LinkedMultiValueMap<>();
            body.add("file", pdfResource);

            HttpEntity<MultiValueMap<String, Object>> requestEntity = new HttpEntity<>(body, pythonHeaders);

            ResponseEntity<String> pythonResponse = restTemplate.postForEntity(
                    pdfMdServiceUrl,
                    requestEntity,
                    String.class
            );

            if (!pythonResponse.getStatusCode().is2xxSuccessful() || pythonResponse.getBody() == null) {
                log.warn("Failed to convert PDF to Markdown for {} (HTTP {})", symbol, pythonResponse.getStatusCode());
                return;
            }

            JsonNode node = objectMapper.readTree(pythonResponse.getBody());
            String fullText = node.path("markdown").asText();

            if (fullText == null || fullText.trim().isEmpty()) {
                log.warn("No text extracted from PDF for {} ({})", symbol, pdfUrl);
                return;
            }

            // ==========================================
            // NEW ROUTING LOGIC (LEAST LOADED PARTITION)
            // ==========================================
            int totalChunks = (int) Math.ceil((double) fullText.length() / CHUNK_SIZE);

            // Get the partition with the fewest assigned chunks
            int targetPartition = getLeastLoadedPartition();

            // Add this PDF's chunks to that partition's total count
            partitionLoads.addAndGet(targetPartition, totalChunks);

            int currentChunk = 1;

            log.info("Route File [{}] ({} chunks) -> Partition {}", symbol, totalChunks, targetPartition);

            for (int i = 0; i < fullText.length(); i += CHUNK_SIZE) {
                int end = Math.min(fullText.length(), i + CHUNK_SIZE);
                String chunkText = fullText.substring(i, end);

                var jsonPayload = objectMapper.createObjectNode();
                jsonPayload.put("symbol", symbol);
                jsonPayload.put("documentId", pdfUrl);
                jsonPayload.put("chunkNumber", currentChunk);
                jsonPayload.put("totalChunks", totalChunks);
                jsonPayload.put("partition", targetPartition);
                jsonPayload.put("text", chunkText);

                String messageString = jsonPayload.toString();
                final int chunkNum = currentChunk;

                kafkaTemplate.send(kafkaTopic, targetPartition, symbol, messageString).whenComplete((result, ex) -> {
                    if (ex == null) {
                        log.info("Published chunk {}/{} for {} to [Partition {}, Offset {}]",
                                chunkNum, totalChunks, symbol,
                                result.getRecordMetadata().partition(),
                                result.getRecordMetadata().offset());
                    } else {
                        log.error("Failed chunk {} for {}: {}", chunkNum, symbol, ex.getMessage(), ex);
                    }
                });

                currentChunk++;
            }

        } catch (Exception e) {
            log.error("Failed to process attachment {}: {}", pdfUrl, e.getMessage(), e);
        }
    }

    /**
     * Finds the partition (0-3) that currently has the fewest chunks assigned to it.
     */
    private int getLeastLoadedPartition() {
        int minLoad = Integer.MAX_VALUE;
        int minPartition = 0;

        for (int i = 0; i < partitionLoads.length(); i++) {
            int currentLoad = partitionLoads.get(i);
            if (currentLoad < minLoad) {
                minLoad = currentLoad;
                minPartition = i;
            }
        }
        return minPartition;
    }
}
