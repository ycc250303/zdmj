package com.zdmj.knowledgeService.service.impl;

import com.zdmj.common.context.CurrentActor;
import com.zdmj.common.exception.BusinessException;
import com.zdmj.common.exception.ErrorCode;
import com.zdmj.knowledgeService.dto.StoredFile;
import com.zdmj.knowledgeService.service.KnowledgeFileStorageService;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;
import static com.zdmj.knowledgeService.dto.StoredFile.MAX_SIZE;

/**
 * 知识文档原文件的本地存储服务，负责上传校验、持久化、读取和删除。
 * 文件路径由认证用户编号和服务器生成的 UUID 组成，并校验目录安全与用户归属。
 */
@Service
public class KnowledgeFileStorageServiceImpl implements KnowledgeFileStorageService {
    private final Path root;

    /**
     * 创建原文件存储服务，校验持久化根目录及其写入和原子移动能力。
     *
     * @param directory 已存在的持久化根目录，必须为不含符号链接的绝对路径
     * @throws IllegalStateException 根目录配置无效、不可写或不支持原子移动
     */
    public KnowledgeFileStorageServiceImpl(@Value("${knowledge.storage.root}") String directory) {
        root = Path.of(directory).toAbsolutePath().normalize();
        try {
            // 1.校验配置路径为已存在且不含符号链接的真实目录。
            if (!Path.of(directory).isAbsolute() || !Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)
                    || !root.equals(root.toRealPath())) {
                throw new IllegalStateException("知识文件根目录必须是已存在的绝对路径，且不能包含符号链接");
            }
            // 2.通过临时文件验证目录写入和原子移动能力，并清理探测文件。
            Path probe = Files.createTempFile(root, ".probe-", ".part");
            Path moved = probe.resolveSibling(probe.getFileName() + ".ready");
            try {
                Files.move(probe, moved, StandardCopyOption.ATOMIC_MOVE);
            } finally {
                Files.deleteIfExists(probe);
                Files.deleteIfExists(moved);
            }
        } catch (IOException exception) {
            throw new IllegalStateException("知识文件目录不可写或不支持原子移动", exception);
        }
    }

    /**
     * 校验上传文件并生成属于当前用户的文件描述，供文档登记和后续写入使用。
     *
     * @param actor 已认证操作者，用于确定原文件所属的用户目录
     * @param file 上传的 PDF 或 Markdown 文件，必须非空且不超过大小上限
     * @return 包含相对标识、原始名称、声明大小和内容类型的文件描述
     * @throws BusinessException 文件为空、超限，或者文件名称及扩展名不符合要求
     */
    @Override
    public StoredFile prepare(CurrentActor actor, MultipartFile file) {
        // 1.校验上传文件非空且声明大小不超过上限。
        if (file == null || file.isEmpty()) {
            throw new BusinessException(ErrorCode.FILE_EMPTY);
        }
        if (file.getSize() > MAX_SIZE) {
            throw new BusinessException(ErrorCode.FILE_SIZE_EXCEEDED);
        }
        // 2.提取原始文件名，排除路径前缀及不合法名称。
        String name = Objects.requireNonNullElse(file.getOriginalFilename(), "");
        name = name.substring(Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\')) + 1);
        if (name.isBlank() || name.length() > 255 || name.chars().anyMatch(Character::isISOControl)) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "文件名称无效");
        }
        // 3.校验支持的扩展名，并统一 Markdown 文件的保存后缀。
        String lower = name.toLowerCase(Locale.ROOT);
        String extension = lower.endsWith(".pdf") ? ".pdf"
                : lower.endsWith(".md") || lower.endsWith(".markdown") ? ".md" : null;
        if (extension == null) {
            throw new BusinessException(ErrorCode.FILE_TYPE_NOT_EXISTS, "仅支持 PDF 和 Markdown 文件");
        }
        // 4.生成当前用户目录内的文件标识，供后续登记和写入使用。
        return new StoredFile("user-" + actor.userId() + "/" + UUID.randomUUID().toString().replace("-", "")
                + extension, name, file.getSize(), extension.equals(".pdf") ? "application/pdf" : "text/markdown");
    }

    /**
     * 持久化已登记的上传原文件，校验实际内容并返回摘要，供业务层确认写入结果。
     *
     * @param actor 已认证操作者
     * @param target 本组件生成并已登记到数据库的文件描述
     * @param file 请求中的原文件
     * @return 原文件内容的 SHA-256，以 64 位小写十六进制字符串表示
     * @throws BusinessException 标识非法、归属不符、读取失败、文件超限、内容非法或存储不可用
     * @throws IllegalStateException 文件目录不安全或正式文件标识已被使用
     */
    @Override
    public String save(CurrentActor actor, StoredFile target, MultipartFile file) {
        // 1.校验用户归属与路径，创建同目录临时文件。
        Path destination = resolve(actor, target.key());
        Path temporary = destination.resolveSibling(destination.getFileName() + ".part");
        try {
            Files.createDirectories(destination.getParent());
            requireDirectory(destination.getParent());
            // 2.边读取上传内容边计算摘要，区分请求读取故障与磁盘写入故障。
            MessageDigest digest = sha256();
            try (InputStream input = uploadInput(file)) {
                try (var output = FileChannel.open(temporary, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE,
                        LinkOption.NOFOLLOW_LINKS)) {
                    byte[] buffer = new byte[8192];
                    long size = 0;
                    int count;
                    while ((count = readUpload(input, buffer)) != -1) {
                        size += count;
                        if (size > MAX_SIZE) {
                            throw new BusinessException(ErrorCode.FILE_SIZE_EXCEEDED);
                        }
                        digest.update(buffer, 0, count);
                        var bytes = ByteBuffer.wrap(buffer, 0, count);
                        while (bytes.hasRemaining()) {
                            output.write(bytes);
                        }
                    }
                    if (size != target.fileSize()) {
                        throw new IOException("文件实际长度与声明不一致");
                    }
                    output.force(true);
                } catch (IOException exception) {
                    throw new BusinessException(ErrorCode.FILE_STORAGE_UNAVAILABLE, exception);
                }
            } catch (IOException exception) {
                throw new BusinessException(ErrorCode.FILE_READ_FAILED, exception);
            }
            // 3.校验内容，原子发布正式文件并刷新目录。
            validateContent(temporary, target.contentType());
            if (Files.exists(destination, LinkOption.NOFOLLOW_LINKS)) {
                throw new IllegalStateException("原文件标识已被使用");
            }
            Files.move(temporary, destination, StandardCopyOption.ATOMIC_MOVE);
            try (FileChannel directory = FileChannel.open(destination.getParent(), StandardOpenOption.READ)) {
                directory.force(true);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (IOException exception) {
            throw new BusinessException(ErrorCode.FILE_STORAGE_UNAVAILABLE, exception);
        }
    }

    /**
     * 校验用户归属后打开原文件，供下载或文档解析使用。
     *
     * @param actor 已认证操作者
     * @param key 当前用户目录内的原文件相对标识
     * @return 原文件输入流，由调用方负责关闭
     * @throws BusinessException 标识非法、归属不符、原文件缺失或存储不可用
     * @throws IllegalStateException 文件目录包含符号链接或无效路径
     */
    @Override
    public InputStream openInputStream(CurrentActor actor, String key) {
        try {
            Path path = resolve(actor, key);
            requireDirectory(path.getParent());
            return Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS);
        } catch (IOException exception) {
            throw new BusinessException(ErrorCode.FILE_STORAGE_UNAVAILABLE, exception);
        }
    }

    /**
     * 校验用户归属后清理原文件及其未完成写入的临时文件，无返回值。
     * 文件已经不存在时视为清理完成。
     *
     * @param actor 已认证操作者
     * @param key 当前用户目录内的原文件相对标识
     * @throws BusinessException 标识非法、归属不符或存储不可用
     * @throws IllegalStateException 文件目录包含符号链接或无效路径
     */
    @Override
    public void delete(CurrentActor actor, String key) {
        try {
            Path path = resolve(actor, key);
            requireDirectory(path.getParent());
            Files.deleteIfExists(path);
            Files.deleteIfExists(path.resolveSibling(path.getFileName() + ".part"));
        } catch (IOException exception) {
            throw new BusinessException(ErrorCode.FILE_STORAGE_UNAVAILABLE, exception);
        }
    }

    /**
     * 打开上传原文件的输入流，将请求读取故障转换为对应的业务异常。
     *
     * @param file 请求中的上传原文件
     * @return 上传输入流，由调用方负责关闭
     * @throws BusinessException 无法打开上传输入流
     */
    private InputStream uploadInput(MultipartFile file) {
        try {
            return file.getInputStream();
        } catch (IOException exception) {
            throw new BusinessException(ErrorCode.FILE_READ_FAILED, exception);
        }
    }

    /**
     * 读取一批上传内容，读取失败时立即抛出保留原始原因的业务异常。
     *
     * @param input 已打开的上传输入流
     * @param buffer 接收本批上传内容的字节缓冲区
     * @return 本次读取的字节数；输入流结束时为 -1
     * @throws BusinessException 上传输入流读取失败
     */
    private int readUpload(InputStream input, byte[] buffer) {
        try {
            return input.read(buffer, 0, buffer.length);
        } catch (IOException exception) {
            throw new BusinessException(ErrorCode.FILE_READ_FAILED, exception);
        }
    }

    /**
     * 校验待保存文件是否符合声明的 PDF 或 Markdown 内容格式，无返回值。
     *
     * @param path 已写入完成的临时文件路径
     * @param contentType 文件描述中的内容类型，取 application/pdf 或 text/markdown
     * @throws BusinessException PDF 文件头无效，或 Markdown 包含非法 UTF-8 编码及不允许的控制字符
     * @throws IOException 临时文件无法打开、读取或关闭
     */
    private void validateContent(Path path, String contentType) throws IOException {
        if (contentType.equals("application/pdf")) {
            // 1.PDF 文件必须具有规定的文件头。
            try (InputStream input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
                if (!Arrays.equals(input.readNBytes(5), "%PDF-".getBytes(StandardCharsets.US_ASCII))) {
                    throw new BusinessException(ErrorCode.VALIDATION_ERROR, "PDF 文件内容无效");
                }
            }
        } else {
            // 2.Markdown 文件必须可按 UTF-8 解码，且仅允许换行、回车和制表控制字符。
            var decoder = StandardCharsets.UTF_8.newDecoder();
            try (var reader = new InputStreamReader(Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS), decoder)) {
                char[] buffer = new char[8192];
                int count;
                while ((count = reader.read(buffer)) != -1) {
                    for (int i = 0; i < count; i++) {
                        char character = buffer[i];
                        if (Character.isISOControl(character) && character != '\n' && character != '\r' && character != '\t') {
                            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "Markdown 文件必须是 UTF-8 文本");
                        }
                    }
                }
            } catch (CharacterCodingException exception) {
                throw new BusinessException(ErrorCode.VALIDATION_ERROR, "Markdown 文件必须是 UTF-8 文本", exception);
            }
        }
    }

    /**
     * 校验原文件标识及用户归属，将其解析为持久化根目录内的文件路径。
     *
     * @param actor 已认证操作者
     * @param key 用户目录与服务器生成的文件名组成的相对标识
     * @return 已校验归属、根目录边界和父目录安全的规范化绝对路径
     * @throws BusinessException 标识格式无效、归属不符或目录无法访问
     * @throws IllegalStateException 路径超出根目录，或目录包含符号链接及无效路径
     */
    private Path resolve(CurrentActor actor, String key) {
        // 1.校验标识格式，并确认文件属于当前用户。
        String prefix = "user-" + actor.userId() + "/";
        if (key == null || !key.matches("user-[1-9][0-9]*/[a-f0-9]{32}\\.(pdf|md)")) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "文件标识无效");
        }
        if (!key.startsWith(prefix)) {
            throw new BusinessException(ErrorCode.NO_PERMISSION);
        }
        // 2.解析规范化路径，校验根目录边界和父目录安全。
        Path path = root.resolve(key).normalize();
        if (!path.startsWith(root)) {
            throw new IllegalStateException("文件路径超出持久化目录");
        }
        requireDirectory(path.getParent());
        return path;
    }

    /**
     * 校验持久化根目录及目标目录的路径安全，无返回值。
     * 目标目录尚未创建时允许后续创建；已存在时必须是没有符号链接的真实目录。
     *
     * @param directory 待校验的用户文件目录
     * @throws BusinessException 无法读取根目录或目标目录的真实路径
     * @throws IllegalStateException 根目录发生变化，或目标目录包含符号链接及无效路径
     */
    private void requireDirectory(Path directory) {
        try {
            if (!root.equals(root.toRealPath()) || (Files.exists(directory, LinkOption.NOFOLLOW_LINKS)
                    && (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)
                    || !directory.equals(directory.toRealPath())))) {
                throw new IllegalStateException("文件目录包含符号链接或无效路径");
            }
        } catch (IOException exception) {
            throw new BusinessException(ErrorCode.FILE_STORAGE_UNAVAILABLE, exception);
        }
    }

    /**
     * 创建用于计算原文件完整性摘要的 SHA-256 实例，无参数。
     *
     * @return 可用于本次文件写入的独立摘要计算实例
     * @throws IllegalStateException 运行环境不支持 SHA-256 算法
     */
    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }
}
