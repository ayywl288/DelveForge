package com.ayywl.delveforge.infrastructure.workbench;

import com.ayywl.delveforge.application.agent.AgentTokenCounter;
import com.ayywl.delveforge.application.workbench.RunCapabilities;
import com.ayywl.delveforge.application.workbench.RunCapabilities.Diagnostic;
import com.ayywl.delveforge.application.workbench.RunCapabilities.Selection;
import com.ayywl.delveforge.application.workbench.RunCapabilities.Skill;
import com.ayywl.delveforge.application.workbench.RunCapabilities.SkillCatalog;
import com.ayywl.delveforge.application.workbench.WorkbenchRejection;

import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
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
    private static final int BATCH = 256;
    private static final int DIRECTORY_ENTRIES = 16 * BATCH;
    private static final int DIAGNOSTICS_LIMIT = 12;
    private static final Pattern NAME = Pattern.compile("[a-z0-9]+(?:-[a-z0-9]+)*");
    private static final Pattern HEADER = Pattern.compile("\\A---\\r?\\n(.*?)\\r?\\n---(?:\\r?\\n|\\z)", Pattern.DOTALL);
    static final String USER_MOUNT = "/opt/delveforge/user-skills";

    private final Path root;
    private final SkillInputFiles files;

    public WorkbenchSkills(Path root) {
        this.root = root.toAbsolutePath().normalize();
        this.files = SkillInputFiles.forRoot(this.root);
    }

    private static WorkbenchRejection invalid(String message) {
        return new WorkbenchRejection(WorkbenchRejection.Kind.INVALID, message);
    }

    private Path user() {
        return root.resolve("user");
    }

    private Path project(String id, String registered) {
        return WorkcopyPaths.registered(root, id, registered);
    }

    private SkillInputFiles inputs(Path base) {
        return base.startsWith(root) ? files : SkillInputFiles.forRoot(base);
    }

    public String directory(String id, String registered, boolean open) {
        Path base = id == null ? user() : project(id, registered);
        Path folder = id == null ? base.resolve("skills") : base.resolve(".agents/skills");
        if (open) {
            try {
                if (id == null) {
                    ensureChild(base);
                }
                ProjectWorkcopies.rejectLink(base);
                if (id != null) {
                    ensureChild(folder.getParent());
                }
                ensureChild(folder);
                var explorer = new ProcessBuilder("explorer.exe", folder.toString());
                McpConfiguration.removeCredentialsFrom(explorer.environment());
                explorer.start();
            } catch (IOException failure) {
                throw invalid("无法打开 Skills 目录，请检查路径是否含链接、目录写入权限，或复制路径手动打开");
            }
        }
        return folder.toString();
    }

    private static void ensureChild(Path path) throws IOException {
        if (Files.notExists(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            Files.createDirectory(path);
        }
        ProjectWorkcopies.rejectLink(path);
        if (!Files.isDirectory(path)) {
            throw new IOException("目录不可用");
        }
    }

    private byte[] read(SkillInputFiles reader, Path file, int max, boolean optional, String label) {
        try {
            return reader.read(file, max);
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
        byte[] value = read(inputs(path), path.resolve("AGENTS.md"), INSTRUCTION_BYTES, true, label);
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
            ProjectWorkcopies.rejectLink(user());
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
        return inspectCatalog(project, registered).skills();
    }

    public SkillCatalog inspectCatalog(String project, String registered) {
        var catalog = new TreeMap<String, Skill>();
        var diagnostics = new ArrayList<Diagnostic>();
        long started = System.nanoTime();
        if (project == null) {
            discover(files, user().resolve("skills"), "user", "user:", USER_MOUNT, catalog, diagnostics, started);
            return new SkillCatalog(List.copyOf(catalog.values()), diagnostics);
        }
        Path local = project(project, registered);
        if (discover(inputs(local), local.resolve(".agents/skills"), "project", "project:" + project + ":",
                "/projects/" + project + "/.agents/skills", catalog, diagnostics, started)) {
            // 项目索引不完整时，无法证明用户同名项未被覆盖。
            discover(files, user().resolve("skills"), "user", "user:", USER_MOUNT, catalog, diagnostics, started);
        }
        return new SkillCatalog(List.copyOf(catalog.values()), diagnostics);
    }

    private boolean discover(SkillInputFiles files, Path base, String scope, String prefix, String mount, Map<String, Skill> catalog,
            List<Diagnostic> diagnostics, long started) {
        List<String> names = new ArrayList<>();
        try {
            files.names(base, name -> {
                if (names.size() >= DIRECTORY_ENTRIES || expired(started)) {
                    throw new ScanLimit();
                }
                names.add(name);
            });
        } catch (NoSuchFileException optional) {
            return true;
        } catch (ScanLimit limit) {
            diagnostics.add(new Diagnostic("scan:" + scope, "Skills 扫描达到上限，目录不完整。请减少目录项后重新检查"));
            return false;
        } catch (IOException failure) {
            diagnostics.add(new Diagnostic("scan:" + scope, "无法安全读取 Skills 目录，目录不完整。请检查路径、链接和权限"));
            return false;
        }
        names.sort(String::compareTo);
        for (int start = 0; start < names.size(); start += BATCH) {
            for (String name : names.subList(start, Math.min(names.size(), start + BATCH))) {
                if (expired(started)) {
                    diagnostics.add(new Diagnostic("scan:" + scope, "Skills 扫描超时，目录不完整。请重新检查"));
                    return false;
                }
                inspect(files, base, prefix, mount, scope, name, catalog, diagnostics);
            }
        }
        return true;
    }

    private static final class ScanLimit extends RuntimeException {}

    private static boolean expired(long started) {
        return System.nanoTime() - started > TimeUnit.SECONDS.toNanos(5);
    }

    private void inspect(SkillInputFiles files, Path base, String prefix, String mount, String scope, String name,
            Map<String, Skill> catalog, List<Diagnostic> diagnostics) {
        Path path = base.resolve(name);
        String safeName = name.substring(0, Math.min(64, name.length())).replaceAll("[^\\p{L}\\p{N}._-]", "?");
        String id = prefix + safeName;
        String label = scope + "/" + safeName + "/SKILL.md";
        try {
            if (!files.directory(path)) {
                return;
            }
            byte[] bytes = files.read(path.resolve("SKILL.md"), METADATA_BYTES);
            String description = description(name, bytes, label);
            catalog.putIfAbsent(name, new Skill(prefix + name, name, scope, description, mount + "/" + name + "/SKILL.md"));
        } catch (NoSuchFileException optional) {
            // 没有 SKILL.md 的目录不属于目录项。
        } catch (IOException failure) {
            diagnose(diagnostics, id, "无法安全读取 " + label + "，请检查文件、链接和权限");
        } catch (WorkbenchRejection malformed) {
            diagnose(diagnostics, id, malformed.getMessage());
        }
    }

    private static void diagnose(List<Diagnostic> diagnostics, String id, String detail) {
        if (diagnostics.size() < DIAGNOSTICS_LIMIT) {
            diagnostics.add(new Diagnostic(id, detail));
        } else if (diagnostics.size() == DIAGNOSTICS_LIMIT) {
            diagnostics.add(new Diagnostic("skills", "另有不可用的 Skill，请检查两处 Skills 目录"));
        }
    }

    private static String description(String name, byte[] bytes, String label) {
        // 只解码 frontmatter，正文的 UTF-8 字符可能恰好跨过发现窗口。
        String prefixBytes = new String(bytes, 0, Math.min(bytes.length, METADATA_BYTES), StandardCharsets.ISO_8859_1);
        boolean bom = bytes.length >= 3 && bytes[0] == (byte) 0xef && bytes[1] == (byte) 0xbb
                && bytes[2] == (byte) 0xbf;
        var header = HEADER.matcher(prefixBytes).region(bom ? 3 : 0, prefixBytes.length());
        if (!header.find()) {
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
        return description;
    }

    public Selection select(String project, String registered, List<String> ids, List<Skill> catalog,
            AgentTokenCounter counter, long inputBudget) {
        if (ids.isEmpty()) {
            return Selection.EMPTY;
        }
        long threshold = Math.min(inputBudget / 10, 16_000);
        var selected = new ArrayList<RunCapabilities.Selected>();
        var references = new StringBuilder("用户在此消息中选择了以下 Skills，请逐一通过 Read 读取：\n");
        var bodies = new StringBuilder();
        boolean hasReferences = false;
        // 限制为了决定是否自动注入而读取的字节；更大的文件仍可在容器中分页读取。
        int bytesLeft = (int) Math.min(2_048_000L, threshold * 128);
        for (String id : ids) {
            Skill skill = catalog.stream().filter(item -> item.id().equals(id)).findFirst()
                    .orElseThrow(() -> invalid("选中的 Skill 当前不可用，请移除或重新检查：" + id));
            if (!NAME.matcher(skill.name()).matches() || skill.name().length() > 64
                    || !(skill.scope().equals("user") || skill.scope().equals("project"))) {
                throw invalid("已保存的 Skill 目录项无效");
            }
            selected.add(skill.selected());

            boolean global = skill.scope().equals("user");
            Path anchor = global ? user() : project(project, registered);
            Path base = anchor.resolve(global ? "skills" : ".agents/skills");
            Path file = base.resolve(skill.name()).resolve("SKILL.md");
            int max = Math.max(METADATA_BYTES, Math.min(bytesLeft, 128 * 1024));
            byte[] bytes = read(inputs(anchor), file, max, false, id);
            description(skill.name(), bytes, id);
            if (bytes.length <= max && bytes.length <= bytesLeft) {
                bytesLeft -= bytes.length;
                String body = "\n[已提供完整 Skill 正文，无需重复 Read " + id + " " + skill.path() + "]\n" + utf8(bytes, id);
                if (RunCapabilities.materialTokens(counter, bodies.toString() + body) <= threshold) {
                    bodies.append(body);
                    continue;
                }
            }
            references.append(id).append(" ").append(skill.path()).append('\n');
            hasReferences = true;
        }
        String material = bodies.toString() + (hasReferences ? "\n" + references : "");
        return new Selection(List.copyOf(selected), material);
    }
}
