package com.ayywl.delveforge.infrastructure.workbench;

import com.ayywl.delveforge.application.agent.AgentTokenCounter;
import com.ayywl.delveforge.application.workbench.RunCapabilities;
import com.ayywl.delveforge.application.workbench.RunCapabilities.Selection;
import com.ayywl.delveforge.application.workbench.RunCapabilities.Skill;
import com.ayywl.delveforge.application.workbench.WorkbenchRejection;

import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/** 仅从工作台的两个固定根读取宿主资料，目录只公开容器可见的路径。 */
public final class WorkbenchSkills {
    private static final int INSTRUCTION_BYTES = 32 * 1024;
    private static final int METADATA_BYTES = 16 * 1024;
    private static final int DIRECTORY_ENTRIES = 256;
    private static final Pattern NAME = Pattern.compile("[a-z0-9]+(?:-[a-z0-9]+)*");
    private static final Pattern HEADER = Pattern.compile("\\A---\\r?\\n(.*?)\\r?\\n---(?:\\r?\\n|\\z)", Pattern.DOTALL);
    static final String USER_MOUNT = "/opt/delveforge/user-skills";

    private final Path root;

    public WorkbenchSkills(Path root) {
        this.root = root;
    }

    private static WorkbenchRejection invalid(String message) {
        return new WorkbenchRejection(WorkbenchRejection.Kind.INVALID, message);
    }

    private Path user() {
        return root.resolve("user");
    }

    private Path project(String id, String registered) {
        Path expected = root.resolve("projects").resolve(id).normalize();
        if (registered == null || !expected.startsWith(root.resolve("projects"))
                || !expected.equals(Path.of(registered).toAbsolutePath().normalize())) {
            throw invalid("项目工作副本位置与登记不符");
        }
        return expected;
    }

    private BasicFileAttributes attributes(Path path) throws IOException {
        // 逐层拒绝当前可见的链接及 Windows junction。检查与后续打开之间仍存在目录替换窗口。
        Path current = root;
        for (Path part : root.relativize(path)) {
            current = current.resolve(part);
            ProjectWorkcopies.rejectLink(current);
        }
        return Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
    }

    private byte[] read(Path file, int max, boolean optional, String label) {
        try {
            if (!attributes(file).isRegularFile()) {
                throw invalid(label + " 必须是普通文件");
            }
            try (var in = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
                byte[] bytes = in.readNBytes(max + 1);
                attributes(file);
                return bytes;
            }
        } catch (NoSuchFileException absent) {
            if (optional) {
                return new byte[0];
            }
            throw invalid(label + " 已不存在，请刷新 Skills");
        } catch (IOException error) {
            throw invalid(label + " 无法安全读取，请检查路径和读取权限");
        }
    }

    private static String utf8(byte[] bytes, String label) {
        try {
            return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
        } catch (IOException malformed) {
            throw invalid(label + " 必须是 UTF-8 文本");
        }
    }

    private byte[] instructions(Path path, String label) {
        byte[] value = read(path.resolve("AGENTS.md"), INSTRUCTION_BYTES, true, label);
        if (value.length > INSTRUCTION_BYTES) {
            throw invalid(label + " 超过 32 KiB，请缩短文件");
        }
        return value;
    }

    public String userInstructions() {
        return utf8(instructions(user(), "用户 AGENTS.md"), "用户 AGENTS.md");
    }

    public void saveUserInstructions(String value) {
        if (value == null || value.getBytes(StandardCharsets.UTF_8).length > INSTRUCTION_BYTES) {
            throw invalid("用户 AGENTS.md 必须是 32 KiB 以内的文本");
        }
        try {
            Files.createDirectories(user());
            attributes(user());
            Path temp = Files.createTempFile(user(), ".instructions-", ".tmp");
            try {
                Files.writeString(temp, value);
                Files.move(temp, user().resolve("AGENTS.md"), StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(temp);
            }
        } catch (IOException failure) {
            throw invalid("用户 AGENTS.md 无法原子保存，请检查目录写入权限");
        }
    }

    public String instructions(String project, String registered) {
        byte[] defaults = instructions(user(), "用户 AGENTS.md");
        byte[] local = instructions(project(project, registered), "项目 AGENTS.md");
        if (defaults.length + local.length > INSTRUCTION_BYTES) {
            throw invalid("用户 AGENTS.md（" + defaults.length + " 字节）与项目 AGENTS.md（"
                    + local.length + " 字节）合计超过 32 KiB");
        }
        if (defaults.length + local.length == 0) {
            return "";
        }
        return "\n以下是用户和项目的持久默认指令。项目指令细化用户默认值，当前明确请求优先，平台权限始终有效。\n"
                + (defaults.length == 0 ? "" : "[用户 AGENTS.md]\n" + utf8(defaults, "用户 AGENTS.md") + "\n")
                + (local.length == 0 ? "" : "[项目 AGENTS.md]\n" + utf8(local, "项目 AGENTS.md") + "\n");
    }

    public List<Skill> catalog(String project, String registered) {
        var catalog = new TreeMap<String, Skill>();
        long started = System.nanoTime();
        discover(user().resolve("skills"), "user", "user:", USER_MOUNT, catalog, started);
        discover(project(project, registered).resolve(".agents/skills"), "project", "project:" + project + ":",
                "/projects/" + project + "/.agents/skills", catalog, started);
        return List.copyOf(catalog.values());
    }

    private void discover(Path base, String scope, String prefix, String mount, Map<String, Skill> catalog, long started) {
        try {
            try {
                attributes(base);
            } catch (NoSuchFileException optional) {
                return;
            }
            try (var entries = Files.newDirectoryStream(base)) {
                int count = 0;
                for (Path path : entries) {
                    if (++count > DIRECTORY_ENTRIES || System.nanoTime() - started > TimeUnit.SECONDS.toNanos(5)) {
                        throw invalid(scope + " Skills 发现超过目录或时间上限，请减少启用的目录");
                    }
                    if (!attributes(path).isDirectory()) {
                        continue;
                    }
                    String name = path.getFileName().toString();
                    Path file = path.resolve("SKILL.md");
                    try {
                        attributes(file);
                    } catch (NoSuchFileException absent) {
                        continue;
                    }
                    String label = scope + "/" + name + "/SKILL.md";
                    byte[] bytes = read(file, METADATA_BYTES, false, label);
                    // 只解码 frontmatter，正文的 UTF-8 字符可能恰好跨过发现窗口。
                    String prefixBytes = new String(bytes, StandardCharsets.ISO_8859_1);
                    boolean bom = bytes.length >= 3 && bytes[0] == (byte) 0xef && bytes[1] == (byte) 0xbb && bytes[2] == (byte) 0xbf;
                    var header = HEADER.matcher(prefixBytes).region(bom ? 3 : 0, prefixBytes.length());
                    if (!header.find() || header.end() > METADATA_BYTES) {
                        throw invalid(label + " 缺少有界的 YAML frontmatter（上限 16 KiB）");
                    }
                    var options = new LoaderOptions();
                    options.setAllowDuplicateKeys(false);
                    options.setMaxAliasesForCollections(0);
                    options.setNestingDepthLimit(8);
                    options.setCodePointLimit(METADATA_BYTES);
                    String yaml = utf8(header.group(1).getBytes(StandardCharsets.ISO_8859_1), label);
                    Object metadata;
                    try {
                        metadata = new Yaml(new SafeConstructor(options)).load(yaml);
                    } catch (RuntimeException malformed) {
                        throw invalid(label + " 的 YAML 元数据无效");
                    }
                    if (!(metadata instanceof Map<?, ?> fields) || name.length() > 64 || !NAME.matcher(name).matches()
                            || !name.equals(fields.get("name")) || !(fields.get("description") instanceof String description)
                            || description.isBlank() || description.codePointCount(0, description.length()) > 1024) {
                        throw invalid(label + " 的 name 必须匹配目录，description 必须为 1 到 1024 个字符");
                    }
                    catalog.put(name, new Skill(prefix + name, name, scope, description, mount + "/" + name + "/SKILL.md"));
                }
            }
        } catch (IOException | java.nio.file.DirectoryIteratorException failure) {
            throw invalid(scope + " Skills 目录无法安全读取，请检查路径、链接和权限");
        }
    }

    public Selection select(String project, String registered, List<String> ids, List<Skill> catalog,
            AgentTokenCounter counter, long inputBudget) {
        if (ids.isEmpty()) {
            return Selection.EMPTY;
        }
        long threshold = Math.min(inputBudget / 10, 16_000);
        var selected = new ArrayList<RunCapabilities.Selected>();
        var references = new StringBuilder("用户在此消息中选择了以下 Skills，请逐一通过 Read 读取：\n");
        var bodies = new StringBuilder("以下是此消息选定的 Skill 资料（独立于用户原文）：\n");
        boolean byReference = false;
        // 限制为了决定是否自动注入而读取的字节；更大的文件仍可在容器中分页读取。
        int bytesLeft = (int) Math.min(2_048_000L, threshold * 128);
        for (String id : ids) {
            Skill skill = catalog.stream().filter(item -> item.id().equals(id)).findFirst()
                    .orElseThrow(() -> invalid("当前任务目录中没有选定的 Skill：" + id));
            selected.add(skill.selected());
            references.append(id).append(" ").append(skill.path()).append('\n');
            Path base = skill.scope().equals("user") ? user().resolve("skills")
                    : project(project, registered).resolve(".agents/skills");
            Path file = base.resolve(skill.name()).resolve("SKILL.md");
            byte[] bytes = read(file, byReference ? 0 : bytesLeft, false, id);
            if (!byReference && bytes.length <= bytesLeft) {
                bytesLeft -= bytes.length;
                bodies.append("\n[").append(id).append(" ").append(skill.path()).append("]\n").append(utf8(bytes, id));
            } else {
                byReference = true;
            }
        }
        String material = !byReference && RunCapabilities.materialTokens(counter, bodies.toString()) <= threshold
                ? bodies.toString() : references.toString();
        return new Selection(List.copyOf(selected), material);
    }
}
