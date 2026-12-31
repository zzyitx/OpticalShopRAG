package com.yizhaoqi.smartpai.service;

import com.yizhaoqi.smartpai.model.DocumentVector;
import com.yizhaoqi.smartpai.repository.DocumentVectorRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.tika.exception.TikaException;
import org.apache.tika.metadata.Metadata;
import org.apache.tika.parser.ParseContext;
import org.apache.tika.parser.AutoDetectParser;
import org.apache.tika.sax.BodyContentHandler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.xml.sax.SAXException;

import java.io.*;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import com.hankcs.hanlp.seg.common.Term;
import com.hankcs.hanlp.tokenizer.StandardTokenizer;

@Service
public class ParseService {

    private static final Logger logger = LoggerFactory.getLogger(ParseService.class);
    private static final String PDF_PARSER_LITEPARSE = "liteparse";
    private static final Pattern LITEPARSE_PAGE_FOOTER_PATTERN = Pattern.compile("(?i)^No\\.\\s*\\d+\\s*/\\s*\\d+%?$");
    private static final Pattern LITEPARSE_QUERY_TOKEN_PATTERN =
            Pattern.compile("(?i)([?&]token=)[^&#\\s]*");

    @Autowired
    private DocumentVectorRepository documentVectorRepository;

    @Autowired
    private UsageQuotaService usageQuotaService;

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Value("${file.parsing.chunk-size}")
    private int chunkSize;

    @Value("${file.parsing.overlap-size:100}")
    private int overlapSize = 100;

    @Value("${file.parsing.min-chunk-size:100}")
    private int minChunkSize = 100;

    @Value("${file.parsing.parent-chunk-size:1048576}")
    private int parentChunkSize;
    
    @Value("${file.parsing.buffer-size:8192}")
    private int bufferSize;
    
    @Value("${file.parsing.max-memory-threshold:0.8}")
    private double maxMemoryThreshold;

    @Value("${file.parsing.pdf.engine:liteparse}")
    private String pdfParsingEngine;

    @Value("${file.parsing.liteparse.command:lit}")
    private String liteParseCommand;

    @Value("${file.parsing.liteparse.ocr-enabled:true}")
    private boolean liteParseOcrEnabled;

    @Value("${file.parsing.liteparse.ocr-language:chi_sim+eng}")
    private String liteParseOcrLanguage;

    @Value("${aliyun.ocr.enabled:false}")
    private boolean aliyunOcrEnabled;

    @Value("${aliyun.ocr.callback-token:}")
    private String aliyunOcrCallbackToken;

    @Value("${server.port:8081}")
    private int serverPort;

    @Value("${server.servlet.context-path:}")
    private String serverContextPath;

    @Value("${file.parsing.liteparse.tessdata-path:}")
    private String liteParseTessdataPath;

    @Value("${file.parsing.liteparse.max-pages:1000}")
    private int liteParseMaxPages;

    @Value("${file.parsing.liteparse.dpi:150}")
    private int liteParseDpi;

    @Value("${file.parsing.liteparse.num-workers:0}")
    private int liteParseNumWorkers;

    @Value("${file.parsing.liteparse.timeout-seconds:300}")
    private long liteParseTimeoutSeconds;

    /**
     * 以流式方式解析文件，将内容分块并保存到数据库，以避免OOM。
     * 采用"父文档-子切片"策略。
     *
     * @param fileMd5    文件的MD5哈希值，用于唯一标识文件
     * @param fileStream 文件输入流，用于读取文件内容
     * @param userId     上传用户ID
     * @param orgTag     组织标签
     * @param isPublic   是否公开
     * @throws IOException   如果文件读取过程中发生错误
     * @throws TikaException 如果文件解析过程中发生错误
     */
    public void parseAndSave(String fileMd5, InputStream fileStream,
            String userId, String orgTag, boolean isPublic) throws IOException, TikaException {
        logger.info("开始流式解析文件，fileMd5: {}, userId: {}, orgTag: {}, isPublic: {}",
                fileMd5, userId, orgTag, isPublic);
        
        checkMemoryThreshold();

        try (BufferedInputStream bufferedStream = new BufferedInputStream(fileStream, bufferSize)) {
            if (isPdfDocument(bufferedStream)) {
                parsePdfAndSave(fileMd5, bufferedStream, userId, orgTag, isPublic);
                logger.info("PDF 文件 LiteParse 页级解析和入库完成，fileMd5: {}", fileMd5);
                return;
            }

            // 创建一个流式处理器，它会在内部处理父块的切分和子块的保存
            StreamingContentHandler handler = new StreamingContentHandler(fileMd5, userId, orgTag, isPublic);
            Metadata metadata = new Metadata();
            ParseContext context = new ParseContext();
            AutoDetectParser parser = new AutoDetectParser();

            // Tika的parse方法会驱动整个流式处理过程
            // 当handler的characters方法接收到足够数据时，会触发分块、切片和保存
            parser.parse(bufferedStream, handler, metadata, context);

            logger.info("文件流式解析和入库完成，fileMd5: {}", fileMd5);

        } catch (SAXException e) {
            logger.error("文档解析失败，fileMd5: {}", fileMd5, e);
            throw new RuntimeException("文档解析失败", e);
        }
    }

    /**
     * 兼容旧版本的解析方法
     */
    public void parseAndSave(String fileMd5, InputStream fileStream) throws IOException, TikaException {
        // 使用默认值调用新方法
        parseAndSave(fileMd5, fileStream, "unknown", "DEFAULT", false);
    }

    public EmbeddingEstimate estimateEmbeddingUsage(InputStream fileStream) throws IOException, TikaException {
        logger.info("开始估算文档 Embedding Token");
        checkMemoryThreshold();

        try (BufferedInputStream bufferedStream = new BufferedInputStream(fileStream, bufferSize)) {
            if (isPdfDocument(bufferedStream)) {
                return estimatePdfEmbeddingUsage(bufferedStream);
            }

            StreamingEstimateHandler handler = new StreamingEstimateHandler();
            Metadata metadata = new Metadata();
            ParseContext context = new ParseContext();
            AutoDetectParser parser = new AutoDetectParser();
            parser.parse(bufferedStream, handler, metadata, context);
            return handler.snapshot();
        } catch (SAXException e) {
            logger.error("文档 Embedding Token 估算失败", e);
            throw new RuntimeException("文档 Embedding Token 估算失败", e);
        }
    }

    private void checkMemoryThreshold() {
        Runtime runtime = Runtime.getRuntime();
        long maxMemory = runtime.maxMemory();
        long totalMemory = runtime.totalMemory();
        long freeMemory = runtime.freeMemory();
        long usedMemory = totalMemory - freeMemory;
        
        double memoryUsage = (double) usedMemory / maxMemory;
        
        if (memoryUsage > maxMemoryThreshold) {
            logger.warn("内存使用率过高: {:.2f}%, 触发垃圾回收", memoryUsage * 100);
            System.gc();
            
            // 重新检查
            usedMemory = runtime.totalMemory() - runtime.freeMemory();
            memoryUsage = (double) usedMemory / maxMemory;
            
            if (memoryUsage > maxMemoryThreshold) {
                throw new RuntimeException("内存不足，无法处理大文件。当前使用率: " + 
                    String.format("%.2f%%", memoryUsage * 100));
            }
        }
    }
    
    /**
     * 内部流式内容处理器，实现了父子文档切分策略的核心逻辑。
     * Tika解析器会调用characters方法，当累积的文本达到"父块"大小时，
     * 就触发processParentChunk方法，进行"子切片"的生成和入库。
     */
    private class StreamingContentHandler extends BodyContentHandler {
        private final StringBuilder buffer = new StringBuilder();
        private final String fileMd5;
        private final String userId;
        private final String orgTag;
        private final boolean isPublic;
        private int savedChunkCount = 0;

        public StreamingContentHandler(String fileMd5, String userId, String orgTag, boolean isPublic) {
            super(-1); // 禁用Tika的内部写入限制，我们自己管理缓冲区
            this.fileMd5 = fileMd5;
            this.userId = userId;
            this.orgTag = orgTag;
            this.isPublic = isPublic;
        }

        @Override
        public void characters(char[] ch, int start, int length) {
            buffer.append(ch, start, length);
            if (buffer.length() >= parentChunkSize) {
                processParentChunk();
            }
        }

        @Override
        public void endDocument() {
            // 处理文档末尾剩余的最后一部分内容
            if (buffer.length() > 0) {
                processParentChunk();
            }
        }

        private void processParentChunk() {
            String parentChunkText = buffer.toString();
            logger.debug("处理父文本块，大小: {} bytes", parentChunkText.length());

            // 1. 将父块分割成更小的、有语义的子切片
            List<String> childChunks = ParseService.this.splitTextIntoChunksWithSemantics(parentChunkText, chunkSize);

            this.savedChunkCount = ParseService.this.saveChildChunks(
                    fileMd5, childChunks, userId, orgTag, isPublic, this.savedChunkCount, null
            );

            buffer.setLength(0);
        }
    }

    private class StreamingEstimateHandler extends BodyContentHandler {
        private final StringBuilder buffer = new StringBuilder();
        private long estimatedTokens = 0L;
        private int estimatedChunkCount = 0;

        private StreamingEstimateHandler() {
            super(-1);
        }

        @Override
        public void characters(char[] ch, int start, int length) {
            buffer.append(ch, start, length);
            if (buffer.length() >= parentChunkSize) {
                processParentChunk();
            }
        }

        @Override
        public void endDocument() {
            if (buffer.length() > 0) {
                processParentChunk();
            }
        }

        private void processParentChunk() {
            List<String> childChunks = ParseService.this.splitTextIntoChunksWithSemantics(buffer.toString(), chunkSize);
            estimatedChunkCount += childChunks.size();
            estimatedTokens += usageQuotaService.estimateEmbeddingTokens(childChunks);
            buffer.setLength(0);
        }

        private EmbeddingEstimate snapshot() {
            return new EmbeddingEstimate(estimatedTokens, estimatedChunkCount);
        }
    }

    /**
     * 将子切片列表保存到数据库。
     *
     * @param fileMd5         文件的 MD5 哈希值
     * @param chunks          子切片文本列表
     * @param userId          上传用户ID
     * @param orgTag          组织标签
     * @param isPublic        是否公开
     * @param startingChunkId 当前批次的起始分片ID
     * @return 保存后总的分片数量
     */
    private int saveChildChunks(String fileMd5, List<String> chunks,
            String userId, String orgTag, boolean isPublic, int startingChunkId, Integer pageNumber) {
        int currentChunkId = startingChunkId;
        for (String chunk : chunks) {
            currentChunkId++;
            var vector = new DocumentVector();
            vector.setFileMd5(fileMd5);
            vector.setChunkId(currentChunkId);
            vector.setTextContent(chunk);
            vector.setPageNumber(pageNumber);
            vector.setAnchorText(buildAnchorText(chunk));
            vector.setUserId(userId);
            vector.setOrgTag(orgTag);
            vector.setPublic(isPublic);
            documentVectorRepository.save(vector);
        }
        logger.info("成功保存 {} 个子切片到数据库", chunks.size());
        return currentChunkId;
    }

    /**
     * 按页解析 PDF、进行语义切片，并将带原始页码的分片保存到数据库。
     * 页码会随 {@link DocumentVector} 持久化，供后续检索结果展示来源位置。
     */
    private void parsePdfAndSave(String fileMd5, InputStream fileStream, String userId, String orgTag, boolean isPublic) throws IOException {
        List<LiteParsePage> pages = parsePdfWithLiteParse(fileStream);
        int savedChunkCount = 0;

        for (LiteParsePage page : pages) {
            String pageText = page.text();
            if (pageText == null || pageText.isBlank()) {
                continue;
            }

            List<String> childChunks = splitTextIntoChunksWithSemantics(pageText, chunkSize);
            savedChunkCount = saveChildChunks(fileMd5, childChunks, userId, orgTag, isPublic, savedChunkCount, page.pageNumber());
        }
    }

    /**
     * 复用正式解析链路预估 PDF 的分片数和 Embedding Token，不执行分片入库。
     */
    private EmbeddingEstimate estimatePdfEmbeddingUsage(InputStream fileStream) throws IOException {
        List<LiteParsePage> pages = parsePdfWithLiteParse(fileStream);
        long estimatedTokens = 0L;
        int estimatedChunkCount = 0;

        for (LiteParsePage page : pages) {
            String pageText = page.text();
            if (pageText == null || pageText.isBlank()) {
                continue;
            }

            List<String> childChunks = splitTextIntoChunksWithSemantics(pageText, chunkSize);
            estimatedChunkCount += childChunks.size();
            estimatedTokens += usageQuotaService.estimateEmbeddingTokens(childChunks);
        }

        return new EmbeddingEstimate(estimatedTokens, estimatedChunkCount);
    }

    /**
     * 调用 LiteParse 命令行进程，将 PDF 输入流转换为经过清洗的页级文本。
     *
     * <p>LiteParse 接收文件路径并将结果写入 JSON 文件，因此这里负责输入流落盘、命令组装、
     * 子进程生命周期管理、输出读取以及临时文件回收。该方法只负责解析，不负责语义切片、
     * 数据库存储或向量化。</p>
     *
     * @param fileStream 待解析的 PDF 输入流；方法会读取该流，但由调用方管理流的关闭
     * @return 按 LiteParse 输出顺序排列、保留页码且已完成文本规范化的页面列表
     * @throws IOException 解析引擎不匹配、临时文件读写、进程启动、超时或结果校验失败时抛出
     */
    private List<LiteParsePage> parsePdfWithLiteParse(InputStream fileStream) throws IOException {
        // 当前 PDF 链路只实现了 LiteParse，避免配置成其他引擎后静默走错解析逻辑。
        if (!PDF_PARSER_LITEPARSE.equalsIgnoreCase(pdfParsingEngine)) {
            throw new IOException("不支持的 PDF 解析引擎: " + pdfParsingEngine);
        }

        // LiteParse CLI 以文件路径作为输入/输出；stdout、stderr 单独落盘，既便于失败诊断，
        // 也避免未消费进程管道导致缓冲区写满后子进程阻塞。
        Path inputPath = Files.createTempFile("paismart-liteparse-", ".pdf");
        Path outputPath = Files.createTempFile("paismart-liteparse-", ".json");
        Path stdoutPath = Files.createTempFile("paismart-liteparse-", ".out");
        Path stderrPath = Files.createTempFile("paismart-liteparse-", ".err");

        try {
            Files.copy(fileStream, inputPath, java.nio.file.StandardCopyOption.REPLACE_EXISTING);

            // 命令参数统一由配置构造；记录日志前按现有规则生成脱敏副本。
            List<String> command = buildLiteParseCommand(inputPath, outputPath);
            logger.info("调用 LiteParse 解析 PDF: command={}", maskLiteParseCommand(command));

            Process process;
            try {
                ProcessBuilder processBuilder = new ProcessBuilder(command)
                        .redirectOutput(stdoutPath.toFile())
                        .redirectError(stderrPath.toFile());
                // Tesseract 语言数据目录属于子进程环境，不修改宿主 JVM 或系统级环境变量。
                applyLiteParseEnvironment(processBuilder);
                process = processBuilder.start();
            } catch (IOException e) {
                throw new IOException("启动 LiteParse 失败，请确认已安装 lit 命令或配置 file.parsing.liteparse.command: " + liteParseCommand, e);
            }

            boolean finished;
            try {
                // 有界等待防止 Kafka 消费线程或同步估算请求被异常 PDF 永久占用。
                finished = process.waitFor(liteParseTimeoutSeconds, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                // 恢复中断标记，让上层线程池仍能感知取消/停机信号。
                Thread.currentThread().interrupt();
                throw new IOException("等待 LiteParse 解析被中断", e);
            }

            if (!finished) {
                process.destroyForcibly();
                throw new IOException("LiteParse 解析超时: " + liteParseTimeoutSeconds + " 秒");
            }

            int exitCode = process.exitValue();
            if (exitCode != 0) {
                String stderr = readProcessLog(stderrPath);
                String stdout = readProcessLog(stdoutPath);
                throw new IOException("LiteParse 解析失败，exitCode=" + exitCode
                        + ", stderr=" + stderr + ", stdout=" + stdout);
            }

            // 仅在进程成功退出后读取结果，并在返回前完成页码兜底和 OCR 文本清洗。
            return readLiteParsePages(outputPath);
        } finally {
            // 无论成功、失败、超时还是中断都回收本次调用创建的临时文件。
            deleteQuietly(inputPath);
            deleteQuietly(outputPath);
            deleteQuietly(stdoutPath);
            deleteQuietly(stderrPath);
        }
    }

    /**
     * 根据当前 OCR、页数、DPI 和并发配置组装 LiteParse CLI 参数。
     */
    private List<String> buildLiteParseCommand(Path inputPath, Path outputPath) {
        List<String> command = new ArrayList<>();
        command.add(liteParseCommand);
        command.add("parse");
        command.add(inputPath.toString());
        command.add("--format");
        command.add("json");
        command.add("--output");
        command.add(outputPath.toString());
        command.add("--max-pages");
        command.add(String.valueOf(liteParseMaxPages));
        command.add("--dpi");
        command.add(String.valueOf(liteParseDpi));

        if (!liteParseOcrEnabled) {
            command.add("--no-ocr");
        } else {
            command.add("--ocr-language");
            command.add(liteParseOcrLanguage);
            String ocrServerUrl = effectiveLiteParseOcrServerUrl();
            if (hasText(ocrServerUrl)) {
                command.add("--ocr-server-url");
                command.add(ocrServerUrl);
            }
        }

        if (liteParseNumWorkers > 0) {
            command.add("--num-workers");
            command.add(String.valueOf(liteParseNumWorkers));
        }

        command.add("--quiet");
        return command;
    }

    private String effectiveLiteParseOcrServerUrl() {
        if (!aliyunOcrEnabled) {
            return "";
        }

        String contextPath = normalizeContextPath(serverContextPath);
        String url = "http://127.0.0.1:" + serverPort + contextPath + "/api/v1/internal/ocr/liteparse";
        if (hasText(aliyunOcrCallbackToken)) {
            url += "?token=" + URLEncoder.encode(aliyunOcrCallbackToken.trim(), StandardCharsets.UTF_8);
        }
        return url;
    }

    private String normalizeContextPath(String contextPath) {
        if (!hasText(contextPath) || "/".equals(contextPath.trim())) {
            return "";
        }
        String normalized = contextPath.trim();
        if (!normalized.startsWith("/")) {
            normalized = "/" + normalized;
        }
        if (normalized.endsWith("/")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        return normalized;
    }

    /**
     * 将本次解析所需的 Tesseract 数据目录注入 LiteParse 子进程环境。
     */
    private void applyLiteParseEnvironment(ProcessBuilder processBuilder) {
        if (hasText(liteParseTessdataPath)) {
            processBuilder.environment().put("TESSDATA_PREFIX", liteParseTessdataPath.trim());
        }
    }

    /**
     * 校验并读取 LiteParse JSON，将缺失页码按输出顺序兜底，并规范化每页 OCR 文本。
     */
    private List<LiteParsePage> readLiteParsePages(Path outputPath) throws IOException {
        JsonNode root = objectMapper.readTree(outputPath.toFile());
        JsonNode pagesNode = root.path("pages");
        if (!pagesNode.isArray()) {
            throw new IOException("LiteParse 输出缺少 pages 数组");
        }

        List<LiteParsePage> pages = new ArrayList<>();
        for (JsonNode pageNode : pagesNode) {
            int pageNumber = pageNode.path("page").asInt(0);
            if (pageNumber <= 0) {
                pageNumber = pages.size() + 1;
            }

            String pageText = pageNode.path("text").asText("");
            pages.add(new LiteParsePage(pageNumber, normalizeLiteParseText(pageText)));
        }

        return pages;
    }

    private String normalizeLiteParseText(String text) {
        if (text == null || text.isBlank()) {
            return "";
        }

        String[] lines = text
                .replace('\u00A0', ' ')
                .replace("\r\n", "\n")
                .replace('\r', '\n')
                .split("\n", -1);

        List<String> cleanedLines = new ArrayList<>(lines.length);
        boolean previousBlank = true;
        for (String line : lines) {
            String cleanedLine = normalizeLiteParseLine(line);
            if (cleanedLine.isBlank() || shouldSkipLiteParseLine(cleanedLine)) {
                if (!previousBlank) {
                    cleanedLines.add("");
                    previousBlank = true;
                }
                continue;
            }

            cleanedLines.add(cleanedLine);
            previousBlank = false;
        }

        return String.join("\n", cleanedLines)
                .trim();
    }

    private String normalizeLiteParseLine(String line) {
        if (line == null) {
            return "";
        }

        // strip 后每段行内空白都在两个非空白字符之间。
        // 清洗只改空白，因此每段可独立决定删除或折叠，未改动的行不必复制。
        String text = line.strip();
        StringBuilder result = null;
        int copiedUntil = 0;
        for (int i = 1; i < text.length(); i++) {
            if (!isLiteParseSpace(text.charAt(i))) {
                continue;
            }
            int start = i;
            do {
                // 页级入口已拆行。若直接传入换行符，仍按原正则区分换行与行内空白。
                if (text.charAt(i) == '\r' || text.charAt(i) == '\n') {
                    return normalizeLiteParseLineWithRegex(text);
                }
                i++;
            } while (isLiteParseSpace(text.charAt(i)));
            char left = text.charAt(start - 1);
            char right = text.charAt(i);
            if (Character.isSurrogate(left) || Character.isSurrogate(right)) {
                // Java 正则对补充平面汉字的前顾与后顾可能不对称，沿用原规则。
                return normalizeLiteParseLineWithRegex(text);
            }
            boolean remove = shouldRemoveLiteParseSpace(left, right);
            if (!remove && i == start + 1 && text.charAt(start) == ' ') {
                continue;
            }
            if (result == null) {
                result = new StringBuilder(text.length());
            }
            result.append(text, copiedUntil, start);
            if (!remove) {
                result.append(' ');
            }
            copiedUntil = i;
        }
        if (result == null) {
            return text.trim();
        }
        return result.append(text, copiedUntil, text.length()).toString().trim();
    }

    private static boolean isLiteParseSpace(char c) {
        // Java 默认 \s 只含普通空格和 U+0009 至 U+000D。
        return c == ' ' || (c >= '\t' && c <= '\r');
    }

    private static boolean shouldRemoveLiteParseSpace(char left, char right) {
        if ("，。！？；：、）】》".indexOf(right) >= 0 || "（【《".indexOf(left) >= 0) {
            return true;
        }
        if (Character.UnicodeScript.of(right) == Character.UnicodeScript.HAN) {
            return isAsciiLetterOrDigit(left) || "，。！？；：、".indexOf(left) >= 0
                    || Character.UnicodeScript.of(left) == Character.UnicodeScript.HAN;
        }
        return isAsciiLetterOrDigit(right) && Character.UnicodeScript.of(left) == Character.UnicodeScript.HAN;
    }

    private static boolean isAsciiLetterOrDigit(char c) {
        return (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9');
    }

    private static String normalizeLiteParseLineWithRegex(String text) {
        String cleaned = text.replaceAll("[ \\t\\x0B\\f]+", " ");

        cleaned = cleaned.replaceAll("(?<=\\p{IsHan})\\s+(?=\\p{IsHan})", "");
        cleaned = cleaned.replaceAll("(?<=[A-Za-z0-9])\\s+(?=\\p{IsHan})", "");
        cleaned = cleaned.replaceAll("(?<=\\p{IsHan})\\s+(?=[A-Za-z0-9])", "");
        cleaned = cleaned.replaceAll("\\s+([，。！？；：、）】》])", "$1");
        cleaned = cleaned.replaceAll("([，。！？；：、])\\s+(?=\\p{IsHan})", "$1");
        cleaned = cleaned.replaceAll("([（【《])\\s+", "$1");
        return cleaned.trim();
    }

    private boolean shouldSkipLiteParseLine(String line) {
        return LITEPARSE_PAGE_FOOTER_PATTERN.matcher(line).matches();
    }

    /**
     * 读取并截断子进程日志，避免异常消息携带过大的 stdout/stderr 内容。
     */
    private String readProcessLog(Path path) {
        try {
            // 失败输出会进入异常及持久化错误消息；先脱敏再截断，避免 token 前缀泄露。
            String content = maskLiteParseText(Files.readString(path, StandardCharsets.UTF_8).trim());
            int maxLength = 2000;
            if (content.length() <= maxLength) {
                return content;
            }
            return content.substring(0, maxLength) + "...";
        } catch (IOException e) {
            return "";
        }
    }

    /**
     * 尽力删除临时文件；清理失败只记调试日志，不覆盖主解析结果或原始异常。
     */
    private void deleteQuietly(Path path) {
        try {
            Files.deleteIfExists(path);
        } catch (IOException e) {
            logger.debug("删除临时文件失败: {}", path, e);
        }
    }

    private boolean isPdfDocument(BufferedInputStream stream) throws IOException {
        stream.mark(bufferSize);
        byte[] header = stream.readNBytes(5);
        stream.reset();
        return header.length == 5 && "%PDF-".equals(new String(header, StandardCharsets.US_ASCII));
    }

    /**
     * 复制命令参数并隐藏明确跟在 {@code --password} 后的值，确保日志记录不会改变实际执行参数。
     */
    private List<String> maskLiteParseCommand(List<String> command) {
        List<String> masked = new ArrayList<>(command.size());
        for (int i = 0; i < command.size(); i++) {
            String arg = command.get(i);
            if (i > 0 && "--password".equals(command.get(i - 1))) {
                masked.add("******");
            } else {
                // 仅修改日志副本，实际传给 LiteParse 的命令仍保留完整 callback token。
                masked.add(maskLiteParseText(arg));
            }
        }
        return masked;
    }

    private String maskLiteParseText(String text) {
        if (text == null) {
            return null;
        }
        List<int[]> sensitiveRanges = new ArrayList<>();
        Matcher queryTokens = LITEPARSE_QUERY_TOKEN_PATTERN.matcher(text);
        while (queryTokens.find()) {
            sensitiveRanges.add(new int[]{queryTokens.end(1), queryTokens.end()});
        }
        if (hasText(aliyunOcrCallbackToken)) {
            String token = aliyunOcrCallbackToken.trim();
            String encodedToken = URLEncoder.encode(token, StandardCharsets.UTF_8);
            // 在原始文本定位所有表示，避免凭据与参数名重叠，或原文中的空格、& 导致部分泄露。
            for (String secret : List.of(aliyunOcrCallbackToken, token, encodedToken,
                    encodedToken.replace("+", "%20"))) {
                int start = text.indexOf(secret);
                while (start >= 0) {
                    sensitiveRanges.add(new int[]{start, start + secret.length()});
                    start = text.indexOf(secret, start + 1);
                }
            }
        }
        sensitiveRanges.sort((first, second) -> Integer.compare(first[0], second[0]));
        StringBuilder masked = new StringBuilder(text.length());
        int cursor = 0;
        for (int i = 0; i < sensitiveRanges.size(); i++) {
            int start = sensitiveRanges.get(i)[0];
            int end = sensitiveRanges.get(i)[1];
            // 合并重叠区间后只遮蔽一次，完整覆盖原文凭据及任意 query token。
            while (i + 1 < sensitiveRanges.size() && sensitiveRanges.get(i + 1)[0] <= end) {
                end = Math.max(end, sensitiveRanges.get(++i)[1]);
            }
            masked.append(text, cursor, start).append("******");
            cursor = end;
        }
        return masked.append(text, cursor, text.length()).toString();
    }

    private boolean hasText(String value) {
        return value != null && !value.trim().isEmpty();
    }

    private String buildAnchorText(String chunk) {
        if (chunk == null || chunk.isBlank()) {
            return null;
        }

        String normalized = chunk.replaceAll("\\s+", " ").trim();
        int maxLength = 120;
        if (normalized.length() <= maxLength) {
            return normalized;
        }
        return normalized.substring(0, maxLength) + "…";
    }

    /**
     * 智能文本分割，保持语义完整性
     */
    private List<String> splitTextIntoChunksWithSemantics(String text, int chunkSize) {
        if (text == null || text.isBlank()) {
            return new ArrayList<>();
        }

        int effectiveChunkSize = Math.max(1, chunkSize);
        List<String> baseChunks = splitTextIntoBaseChunks(text, effectiveChunkSize);
        List<String> mergedChunks = mergeSmallChunks(baseChunks, effectiveChunkSize);
        return addSemanticOverlap(mergedChunks, effectiveChunkSize);
    }

    private List<String> splitTextIntoBaseChunks(String text, int chunkSize) {
        List<String> chunks = new ArrayList<>();

        String[] paragraphs = text.split("\n\n+");

        StringBuilder currentChunk = new StringBuilder();

        for (String paragraph : paragraphs) {
            if (paragraph == null || paragraph.isBlank()) {
                continue;
            }

            paragraph = paragraph.trim();

            if (paragraph.length() > chunkSize) {
                if (currentChunk.length() > 0) {
                    chunks.add(currentChunk.toString().trim());
                    currentChunk = new StringBuilder();
                }

                // 按句子分割长段落
                List<String> sentenceChunks = splitLongParagraph(paragraph, chunkSize);
                chunks.addAll(sentenceChunks);
            }
            else if (currentChunk.length() + paragraph.length() + paragraphSeparatorLength(currentChunk) > chunkSize) {
                    chunks.add(currentChunk.toString().trim());
                currentChunk = new StringBuilder(paragraph);
            }
            else {
                if (currentChunk.length() > 0) {
                    currentChunk.append("\n\n");
                }
                currentChunk.append(paragraph);
            }
        }

        if (currentChunk.length() > 0) {
            chunks.add(currentChunk.toString().trim());
        }

        return chunks;
    }

    private int paragraphSeparatorLength(StringBuilder currentChunk) {
        return currentChunk.length() > 0 ? 2 : 0;
    }

    private List<String> mergeSmallChunks(List<String> chunks, int chunkSize) {
        List<String> merged = new ArrayList<>();
        int effectiveMinChunkSize = normalizedMinChunkSize(chunkSize);
        int maxMergedChunkSize = chunkSize + normalizedOverlapSize(chunkSize);

        for (String chunk : chunks) {
            String normalizedChunk = normalizeChunk(chunk);
            if (normalizedChunk.isEmpty()) {
                continue;
            }

            if (!merged.isEmpty()) {
                String previous = merged.get(merged.size() - 1);
                String combined = combineChunks(previous, normalizedChunk);
                if ((normalizedChunk.length() < effectiveMinChunkSize || previous.length() < effectiveMinChunkSize)
                        && combined.length() <= maxMergedChunkSize) {
                    merged.set(merged.size() - 1, combined);
                    continue;
                }
            }

            merged.add(normalizedChunk);
        }

        return merged;
    }

    private String normalizeChunk(String chunk) {
        return chunk == null ? "" : chunk.trim();
    }

    private int normalizedMinChunkSize(int chunkSize) {
        if (minChunkSize <= 0) {
            return 0;
        }
        return Math.min(minChunkSize, chunkSize);
    }

    private int normalizedOverlapSize(int chunkSize) {
        if (overlapSize <= 0 || chunkSize <= 1) {
            return 0;
        }
        return Math.min(overlapSize, chunkSize - 1);
    }

    private String combineChunks(String first, String second) {
        if (first == null || first.isBlank()) {
            return normalizeChunk(second);
        }
        if (second == null || second.isBlank()) {
            return normalizeChunk(first);
        }
        return normalizeChunk(first) + "\n\n" + normalizeChunk(second);
    }

    private List<String> addSemanticOverlap(List<String> chunks, int chunkSize) {
        int effectiveOverlapSize = normalizedOverlapSize(chunkSize);
        if (effectiveOverlapSize <= 0 || chunks.size() <= 1) {
            return chunks;
        }

        List<String> overlappedChunks = new ArrayList<>(chunks.size());
        overlappedChunks.add(chunks.get(0));

        for (int i = 1; i < chunks.size(); i++) {
            String overlapText = buildOverlapText(chunks.get(i - 1), effectiveOverlapSize);
            String currentChunk = chunks.get(i);
            if (overlapText.isEmpty()) {
                overlappedChunks.add(currentChunk);
            } else {
                overlappedChunks.add(overlapText + "\n\n" + currentChunk);
            }
        }

        return overlappedChunks;
    }

    private String buildOverlapText(String text, int maxLength) {
        if (text == null || text.isBlank() || maxLength <= 0) {
            return "";
        }

        List<String> sentences = splitIntoSentenceUnits(text);
        StringBuilder overlap = new StringBuilder();

        for (int i = sentences.size() - 1; i >= 0; i--) {
            String sentence = sentences.get(i).trim();

            if (sentence.length() > maxLength) {
                return overlap.isEmpty()
                        ? tailByTokenBoundary(sentence, maxLength)
                        : overlap.toString().trim();
            }

            if (overlap.length() + sentence.length() > maxLength) {
                break;
            }

            overlap.insert(0, sentence);
        }

        return overlap.toString().trim();
    }

    private List<String> splitIntoSentenceUnits(String text) {
        List<String> sentences = new ArrayList<>();
        Matcher matcher = Pattern.compile("[^。！？；.!?;]+[。！？；.!?;]?").matcher(text);
        while (matcher.find()) {
            String sentence = matcher.group().trim();
            if (!sentence.isEmpty()) {
                sentences.add(sentence);
            }
        }

        if (sentences.isEmpty()) {
            sentences.add(text.trim());
        }
        return sentences;
    }

    private String tailByTokenBoundary(String text, int maxLength) {
        if (text == null || text.isBlank() || maxLength <= 0) {
            return "";
        }

        String normalized = text.trim();
        if (normalized.length() <= maxLength) {
            return normalized;
        }

        try {
            List<Term> termList = StandardTokenizer.segment(normalized);
            StringBuilder tail = new StringBuilder();
            for (int i = termList.size() - 1; i >= 0; i--) {
                String word = termList.get(i).word;
                if (word == null || word.isEmpty()) {
                    continue;
                }
                if (tail.length() + word.length() > maxLength) {
                    break;
                }
                tail.insert(0, word);
            }

            if (!tail.isEmpty()) {
                return tail.toString();
            }
        } catch (Exception e) {
            logger.debug("HanLP overlap 边界处理失败，使用字符兜底: {}", e.getMessage());
        }

        return normalized.substring(Math.max(0, normalized.length() - maxLength));
    }

    private record LiteParsePage(int pageNumber, String text) {
    }

    /**
     * 分割长段落，按句子边界
     */
    private List<String> splitLongParagraph(String paragraph, int chunkSize) {
        List<String> chunks = new ArrayList<>();

        String[] sentences = paragraph.split("(?<=[。！？；])|(?<=[.!?;])\\s+");

        StringBuilder currentChunk = new StringBuilder();

        for (String sentence : sentences) {
            if (currentChunk.length() + sentence.length() > chunkSize) {
                if (currentChunk.length() > 0) {
                    chunks.add(currentChunk.toString().trim());
                    currentChunk = new StringBuilder();
                }

                // 如果单个句子太长，按词分割
                if (sentence.length() > chunkSize) {
                    chunks.addAll(splitLongSentence(sentence, chunkSize));
                } else {
                    currentChunk.append(sentence);
                }
            } else {
                currentChunk.append(sentence);
            }
        }

        if (currentChunk.length() > 0) {
            chunks.add(currentChunk.toString().trim());
        }

        return chunks;
    }

    /**
     * 使用HanLP智能分割超长句子，中文按语义切割
     */
    private List<String> splitLongSentence(String sentence, int chunkSize) {
        List<String> chunks = new ArrayList<>();
        
        try {
            List<Term> termList = StandardTokenizer.segment(sentence);
            
            StringBuilder currentChunk = new StringBuilder();
            for (Term term : termList) {
                String word = term.word;
                
                if (currentChunk.length() + word.length() > chunkSize && !currentChunk.isEmpty()) {
                    chunks.add(currentChunk.toString());
                    currentChunk = new StringBuilder();
                }
                
                currentChunk.append(word);
            }
            
            if (!currentChunk.isEmpty()) {
                chunks.add(currentChunk.toString());
            }
            
            logger.debug("HanLP智能分词成功，原文长度: {}, 分词数: {}, 分块数: {}", 
                    sentence.length(), termList.size(), chunks.size());
                    
        } catch (Exception e) {
            logger.warn("HanLP分词异常: {}, 使用字符分割作为备用方案", e.getMessage());
            chunks = splitByCharacters(sentence, chunkSize);
         }
        
        return chunks;
    }
    
    /**
     * 备用方案：按字符分割
     */
    private List<String> splitByCharacters(String sentence, int chunkSize) {
        List<String> chunks = new ArrayList<>();
        StringBuilder currentChunk = new StringBuilder();

        for (int i = 0; i < sentence.length(); i++) {
            char c = sentence.charAt(i);

            if (currentChunk.length() + 1 > chunkSize && !currentChunk.isEmpty()) {
                chunks.add(currentChunk.toString());
                currentChunk = new StringBuilder();
            }

            currentChunk.append(c);
        }

        if (!currentChunk.isEmpty()) {
            chunks.add(currentChunk.toString());
        }

        return chunks;
    }

    public record EmbeddingEstimate(long estimatedTokens, int estimatedChunkCount) {
    }
}
