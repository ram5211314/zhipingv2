package cn.zhiping;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;

/** One-shot maintenance process. No web endpoints, Spring context or task consumers. */
public final class AttachmentTransfer {
    private static final Path ROOT = Path.of("/snapshot");

    private static String setting(String name) {
        String value = System.getenv("ZHIPING_S3_" + name);
        if (value == null || value.isBlank()) throw new IllegalStateException("缺少对象存储配置 " + name);
        return value;
    }

    private record Item(String id, String key, int size, String type) {
        static Item parse(String line) throws IOException {
            String[] fields = line.split("\t", -1);
            if (fields.length != 4 || !fields[0].matches("[1-9][0-9]*")
                    || !fields[1].matches("resumes/[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}")
                    || !fields[3].matches("[a-z]+/[a-z0-9.+-]+")) {
                throw new IOException("附件引用格式错误");
            }
            int size = Integer.parseInt(fields[2]);
            if (size < 1 || size > ResumeStorage.MAX_FILE_SIZE) throw new IOException("附件大小异常");
            return new Item(fields[0], fields[1], size, fields[3]);
        }

        byte[] download(S3Client s3, String bucket) throws IOException {
            try (var stream = s3.getObject(r -> r.bucket(bucket).key(key))) {
                byte[] bytes = stream.readNBytes(size + 1);
                if (bytes.length != size) throw new IOException("附件长度不符 " + id);
                return bytes;
            }
        }
    }

    public static void main(String[] args) throws IOException {
        boolean restore = args.length == 1 && "restore".equals(args[0]);
        if (!restore && (args.length != 1 || !"backup".equals(args[0]))) {
            throw new IllegalArgumentException("指定 backup 或 restore");
        }
        String bucket = setting("BUCKET");
        Path archive = ROOT.resolve("objects.zip");
        int count = 0;
        try (var s3 = ResumeStorage.client(setting("ENDPOINT"), setting("REGION"),
                     setting("ACCESS_KEY"), setting("SECRET_KEY"));
             var rows = Files.newBufferedReader(ROOT.resolve("objects.tsv"));
             var out = restore ? null : new ZipOutputStream(Files.newOutputStream(archive,
                     java.nio.file.StandardOpenOption.CREATE_NEW));
             var in = restore ? new ZipInputStream(Files.newInputStream(archive)) : null) {
            if (restore && !s3.listObjectsV2(r -> r.bucket(bucket).maxKeys(1)).contents().isEmpty()) {
                throw new IOException("目标存储桶非空");
            }
            for (String row; (row = rows.readLine()) != null; count++) {
                Item item = Item.parse(row);
                if (!restore) {
                    out.putNextEntry(new ZipEntry(item.id()));
                    out.write(item.download(s3, bucket));
                    out.closeEntry();
                    continue;
                }
                // Never extract paths from the archive or use an archive name as the S3 key.
                ZipEntry entry = in.getNextEntry();
                if (entry == null || !entry.getName().equals(item.id())) throw new IOException("附件编号不符");
                byte[] bytes = in.readNBytes(item.size() + 1);
                if (bytes.length != item.size()) throw new IOException("归档长度不符 " + item.id());
                s3.putObject(r -> r.bucket(bucket).key(item.key()).contentType(item.type()),
                        RequestBody.fromBytes(bytes));
                if (!Arrays.equals(bytes, item.download(s3, bucket))) {
                    throw new IOException("附件回读校验失败 " + item.id());
                }
            }
            if (restore && in.getNextEntry() != null) throw new IOException("归档中存在额外附件");
        }
        System.out.println("Object transfer " + args[0] + " verified=" + count);
    }
}
