package com.arte.app.web.controller.tools;

import com.arte.core.pojo.ResultContext;
import com.arte.core.utils.PdfUtil;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.http.codec.multipart.FilePart;
import org.springframework.http.codec.multipart.FormFieldPart;
import org.springframework.http.codec.multipart.Part;
import org.springframework.util.MultiValueMap;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.web.bind.annotation.RequestPart;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.RejectedExecutionException;

/**
 * PDF 工具接口。文件处理结果写入运行后端的本机目录。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/9/11 11:47 ✾
 */
@Slf4j
@RestController
@RequestMapping("/tools/pdf")
public class PdfController {

    private static final String DEFAULT_FOLDER = "arte-pdf";
    private static final int PDF_WORKERS = 2;
    private static final int QUEUED_TASKS_PER_WORKER = 2;

    // 同步读取磁盘 Part 时由 WebFlux 的文件调度器供给数据，PDF 工作不能占用同一个工作位。
    private final Scheduler pdfWorkers = Schedulers.newBoundedElastic(PDF_WORKERS, QUEUED_TASKS_PER_WORKER, "pdf-work");

    @ExceptionHandler(RejectedExecutionException.class)
    public ResponseEntity<ResultContext<Void>> rejectWhenBusy() {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(ResultContext.fail("PDF 处理繁忙，请稍后重试"));
    }

    @PreDestroy
    void closePdfWorkers() {
        pdfWorkers.dispose();
    }

    /**
     * 读取页数和书签，供前端构建可多选的页面大纲。
     */
    @PreAuthorize("hasAnyAuthority('admin','pdf:handle')")
    @PostMapping("/metadata")
    public Mono<ResultContext<PdfMetadataResponse>> metadata(@RequestPart("file") FilePart file) {
        return Mono.fromCallable(() -> {
            return withPdf(file, pdf -> {
                PdfUtil.PdfInfo info = PdfUtil.readInfo(pdf);
                return new PdfMetadataResponse(info.pageCount(), info.title(), info.outlines(),
                        defaultOutputDir().toString());
            });
        }).subscribeOn(pdfWorkers);
    }

    /**
     * 将全部或指定页面转为图片。
     */
    @PostMapping("/to-pic")
    @PreAuthorize("hasAnyAuthority('admin','pdf:handle')")
    public Mono<ResultContext<PdfOperationResponse>> toPic(@RequestPart("file") FilePart file, ServerWebExchange exchange) {
        return exchange.getMultipartData().flatMap(fields -> Mono.fromCallable(() -> withPdf(file, pdf -> {
            PdfUtil.PdfInfo info = PdfUtil.readInfo(pdf);
            List<Integer> selectedPages = resolvePages(value(exchange, fields, "pages", ""),
                    enabled(exchange, fields, "exportAll", "false"), info.pageCount());
            Path targetDir = resolveOutputDir(value(exchange, fields, "outputDir", ""));
            PdfUtil.ImageOptions options = new PdfUtil.ImageOptions(
                    PdfUtil.ImageFormat.from(value(exchange, fields, "format", "PNG")),
                    Integer.parseInt(value(exchange, fields, "quality", "92")) / 100F,
                    Float.parseFloat(value(exchange, fields, "dpi", "300")), enabled(exchange, fields, "stitch", "false"),
                    PdfUtil.ColorMode.from(value(exchange, fields, "colorMode", "COLOR")));
            List<Path> outputs = PdfUtil.convertPagesToImages(pdf, targetDir, sourceBaseName(file), selectedPages, options);
            return response(targetDir, outputs, selectedPages);
        })).subscribeOn(pdfWorkers));
    }

    /** 抽取选定页面组成一个新 PDF。 */
    @PostMapping({"/split", "/extract"})
    @PreAuthorize("hasAnyAuthority('admin','pdf:handle')")
    public Mono<ResultContext<PdfOperationResponse>> extract(@RequestPart("file") FilePart file, ServerWebExchange exchange) {
        return exchange.getMultipartData().flatMap(fields -> Mono.fromCallable(() -> withPdf(file, pdf -> {
            PdfUtil.PdfInfo info = PdfUtil.readInfo(pdf);
            List<Integer> selectedPages = resolvePages(value(exchange, fields, "pages", ""), false, info.pageCount());
            Path targetDir = resolveOutputDir(value(exchange, fields, "outputDir", ""));
            Path output = targetDir.resolve(pdfFileName(value(exchange, fields, "outputName", ""), sourceBaseName(file) + "-extract"));
            PdfUtil.extractPages(pdf, output, selectedPages);
            return response(targetDir, List.of(output), selectedPages);
        })).subscribeOn(pdfWorkers));
    }

    /** 将选定页面各自拆成单页 PDF。 */
    @PostMapping("/split-pages")
    @PreAuthorize("hasAnyAuthority('admin','pdf:handle')")
    public Mono<ResultContext<PdfOperationResponse>> splitPages(@RequestPart("file") FilePart file, ServerWebExchange exchange) {
        return exchange.getMultipartData().flatMap(fields -> Mono.fromCallable(() -> withPdf(file, pdf -> {
            PdfUtil.PdfInfo info = PdfUtil.readInfo(pdf);
            List<Integer> selectedPages = resolvePages(value(exchange, fields, "pages", ""),
                    enabled(exchange, fields, "exportAll", "true"), info.pageCount());
            Path targetDir = resolveOutputDir(value(exchange, fields, "outputDir", ""));
            List<Path> outputs = PdfUtil.splitToSinglePageDocuments(pdf, targetDir, sourceBaseName(file), selectedPages);
            return response(targetDir, outputs, selectedPages);
        })).subscribeOn(pdfWorkers));
    }

    /** 按上传顺序合并 PDF。 */
    @PostMapping("/merge")
    @PreAuthorize("hasAnyAuthority('admin','pdf:handle')")
    public Mono<ResultContext<PdfOperationResponse>> merge(@RequestPart("files") List<FilePart> files, ServerWebExchange exchange) {
        return exchange.getMultipartData().flatMap(fields -> Mono.<ResultContext<PdfOperationResponse>>fromCallable(() -> {
            if (files == null || files.isEmpty()) return ResultContext.fail("至少上传一个 PDF 文件");
            List<Path> temporaryFiles = new ArrayList<>();
            try {
                long remaining = MAX_UPLOAD_BYTES;
                for (FilePart file : files) {
                    validatePdf(file);
                    Path path = saveTemporary(file, remaining);
                    temporaryFiles.add(path);
                    remaining -= Files.size(path);
                }
                Path targetDir = resolveOutputDir(value(exchange, fields, "outputDir", ""));
                Path output = targetDir.resolve(pdfFileName(value(exchange, fields, "outputName", "merged"), "merged"));
                PdfUtil.mergeDocuments(temporaryFiles, output);
                return ResultContext.success(response(targetDir, List.of(output), List.of()));
            } catch (Exception e) {
                log.error("PDF 合并失败", e);
                return ResultContext.exception(e);
            } finally {
                temporaryFiles.forEach(PdfController::deleteQuietly);
            }
        }).subscribeOn(pdfWorkers));
    }

    private static String value(ServerWebExchange exchange, MultiValueMap<String, Part> fields, String name, String fallback) {
        String value = exchange.getRequest().getQueryParams().getFirst(name);
        if (value == null && fields.getFirst(name) instanceof FormFieldPart field) value = field.value();
        return value == null || value.isEmpty() ? fallback : value;
    }

    private static boolean enabled(ServerWebExchange exchange, MultiValueMap<String, Part> fields, String name, String fallback) {
        return Boolean.TRUE.equals(org.springframework.core.convert.support.DefaultConversionService.getSharedInstance()
                .convert(value(exchange, fields, name, fallback), Boolean.class));
    }

    private static final long MAX_UPLOAD_BYTES = 10 * 1024 * 1024;

    private <T> ResultContext<T> withPdf(FilePart file, PdfTask<T> task) {
        Path temporaryFile = null;
        try {
            validatePdf(file);
            temporaryFile = saveTemporary(file, MAX_UPLOAD_BYTES);
            return ResultContext.success(task.apply(temporaryFile));
        } catch (Exception e) {
            log.error("PDF 处理失败", e);
            return ResultContext.fail("PDF 处理失败: " + safeMessage(e));
        } finally {
            deleteQuietly(temporaryFile);
        }
    }

    private static void validatePdf(FilePart file) {
        if (file == null) {
            throw new IllegalArgumentException("请选择 PDF 文件");
        }
        String fileName = file.filename();
        if (fileName == null || !fileName.toLowerCase(Locale.ROOT).endsWith(".pdf")) {
            throw new IllegalArgumentException("仅支持 PDF 文件");
        }
    }

    private static Path saveTemporary(FilePart file, long remaining) throws IOException {
        Path temporaryFile = Files.createTempFile("arte-pdf-", ".pdf");
        try (var input = DataBufferUtils.subscriberInputStream(file.content(), 1);
             var output = Files.newOutputStream(temporaryFile)) {
            byte[] buffer = new byte[8192];
            long total = 0;
            for (int count; (count = input.read(buffer)) != -1; ) {
                total += count;
                if (total > remaining) throw new IllegalArgumentException("PDF upload exceeds 10 MiB");
                output.write(buffer, 0, count);
            }
            if (total == 0) throw new IllegalArgumentException("PDF file is empty");
        } catch (IOException | RuntimeException failure) {
            Files.deleteIfExists(temporaryFile);
            throw failure;
        }
        return temporaryFile;
    }

    private static List<Integer> resolvePages(String expression, boolean exportAll, int pageCount) {
        List<Integer> pages = exportAll
                ? PdfUtil.allPages(pageCount) : PdfUtil.parsePageSelection(expression, pageCount);
        if (pages.isEmpty()) {
            throw new IllegalArgumentException("请在页面大纲中选择页面，或输入页码范围");
        }
        return pages;
    }

    private static Path resolveOutputDir(String outputDir) {
        if (outputDir == null || outputDir.isBlank()) {
            return defaultOutputDir();
        }
        String path = outputDir.trim();
        if (path.equals("~")) {
            path = System.getProperty("user.home");
        } else if (path.startsWith("~/") || path.startsWith("~\\")) {
            path = Path.of(System.getProperty("user.home"), path.substring(2)).toString();
        }
        return Path.of(path).toAbsolutePath().normalize();
    }

    private static Path defaultOutputDir() {
        return Path.of(System.getProperty("user.home"), "Downloads", DEFAULT_FOLDER)
                .toAbsolutePath().normalize();
    }

    private static String sourceBaseName(FilePart file) {
        String fileName = file.filename();
        if (fileName == null || fileName.isBlank()) {
            return "document";
        }
        int dot = fileName.lastIndexOf('.');
        return sanitizeFileName(dot > 0 ? fileName.substring(0, dot) : fileName, "document");
    }

    private static String pdfFileName(String requestedName, String fallback) {
        String baseName = requestedName == null ? "" : requestedName.trim();
        if (baseName.toLowerCase(Locale.ROOT).endsWith(".pdf")) {
            baseName = baseName.substring(0, baseName.length() - 4);
        }
        return sanitizeFileName(baseName, fallback) + ".pdf";
    }

    private static String sanitizeFileName(String value, String fallback) {
        String sanitized = value == null ? "" : value.replaceAll("[\\\\/:*?\"<>|]", "_").trim();
        return sanitized.isBlank() ? fallback : sanitized;
    }

    private static PdfOperationResponse response(Path outputDir, List<Path> files, List<Integer> pages) {
        List<String> paths = files.stream()
                .map(path -> path.toAbsolutePath().normalize().toString())
                .toList();
        return new PdfOperationResponse(outputDir.toAbsolutePath().normalize().toString(), paths, pages);
    }

    private static String safeMessage(Exception e) {
        return e.getMessage() == null || e.getMessage().isBlank()
                ? e.getClass().getSimpleName() : e.getMessage();
    }

    private static void deleteQuietly(Path path) {
        if (path == null) {
            return;
        }
        try {
            Files.deleteIfExists(path);
        } catch (IOException e) {
            log.warn("临时 PDF 删除失败: {}", path, e);
        }
    }

    @FunctionalInterface
    private interface PdfTask<T> {
        T apply(Path pdf) throws Exception;
    }

    public record PdfMetadataResponse(int pageCount, String title, List<PdfUtil.OutlineEntry> outlines,
                                      String defaultOutputDir) {
    }

    public record PdfOperationResponse(String outputDir, List<String> files, List<Integer> pages) {
    }
}
