package io.cloudweave.knowledge;

import io.cloudweave.common.Fault;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.text.PDFTextStripper;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.*;
import java.util.List;

/**
 * Both preview and worker run the same extraction and chunking code. No OCR or external parsers.
 */
final class DocumentParser {
    private DocumentParser() {}

    static List<String> parse(byte[] bytes, boolean pdf, int size, int overlap) {
        if (bytes.length == 0 || bytes.length > 1048576)
            throw Fault.invalid("文件大小须在 1 字节到 1 MiB 之间");
        try {
            String text;
            if (pdf) {
                try (var doc = Loader.loadPDF(bytes)) {
                    if (doc.isEncrypted() || doc.getNumberOfPages() > 32)
                        throw Fault.invalid("仅接受未加密、最多 32 页的文本 PDF");
                    text = new PDFTextStripper().getText(doc);
                }
            } else
                text =
                        StandardCharsets.UTF_8
                                .newDecoder()
                                .decode(ByteBuffer.wrap(bytes))
                                .toString();
            if (text.isBlank() || text.indexOf(0) >= 0) throw Fault.invalid("未提取到有效文本，扫描件请先 OCR");
            return TextIndex.split(text, size, overlap);
        } catch (IOException e) {
            throw Fault.invalid("请检查文件内容、PDF 格式或 UTF-8 编码");
        }
    }
}
