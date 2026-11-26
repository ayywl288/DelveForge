package com.ayywl.delveforge.infrastructure.workbench;

import com.ayywl.delveforge.application.workbench.Workbench;
import com.ayywl.delveforge.domain.workbench.RunState;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/** 验证生产网络的下载、项目私有仓库和离线构建。 */
class RemoteDownloadsDockerTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String PROBE = """
            <project><modelVersion>4.0.0</modelVersion><groupId>sample</groupId><artifactId>probe</artifactId>
            <version>1</version><properties><maven.compiler.release>21</maven.compiler.release></properties>
            <dependencies><dependency><groupId>org.json</groupId><artifactId>json</artifactId>
            <version>20240303</version></dependency></dependencies></project>
            """;
    private static final String BUILD = """
            set -eu
            mvn -B -ntp -C -f library/pom.xml install > install.log 2>&1
            mvn -B -ntp -C -f consumer/pom.xml package > consumer.log 2>&1
            file=/state/cache/maven/fixture/shared/1/shared-1.jar
            test "$(java -cp "consumer/target/classes:$file" Use)" = "$(cat owner)"
            sha256sum "$file" > private.sha
            for manager in npm pnpm; do
                (cd "$manager-app"; "$manager" install >install.log 2>&1; "$manager" run build >build.log 2>&1
                 node -e "if(process.platform!=='linux'||require('./dist/app.cjs').owner!==require('fs').readFileSync('../owner','utf8'))process.exit(1)")
            done
            npm config get cache > npm-cache
            pnpm store path > pnpm-store
            """;

    private static final String PRIVATE_ORIGIN = """
            set -eu
            folder="$PWD/origin/org/delveforge/fixture/from-private/1"
            mkdir -p "$folder" origin-consumer
            jar --create --file "$folder/from-private-1.jar" owner
            cat > "$folder/from-private-1.pom" <<'POM'
            <project><modelVersion>4.0.0</modelVersion><groupId>org.delveforge.fixture</groupId>
            <artifactId>from-private</artifactId><version>1</version></project>
            POM
            for f in "$folder"/*.jar "$folder"/*.pom; do sha1sum "$f" | cut -d' ' -f1 > "$f.sha1"; done
            cat > origin-consumer/pom.xml <<POM
            <project><modelVersion>4.0.0</modelVersion><groupId>sample</groupId><artifactId>origin-check</artifactId><version>1</version>
            <repositories><repository><id>project-private</id><url>file://$PWD/origin</url></repository></repositories>
            <dependencies><dependency><groupId>org.delveforge.fixture</groupId><artifactId>from-private</artifactId><version>1</version></dependency></dependencies></project>
            POM
            mvn -B -ntp -C -f origin-consumer/pom.xml package >origin.log 2>&1
            local=/state/cache/maven/org/delveforge/fixture/from-private/1
            grep -Fq 'from-private-1.jar>project-private=' "$local/_remote.repositories"
            test "$(unzip -p "$local/from-private-1.jar" owner)" = "$(cat owner)"
            mvn -o -B -ntp -f origin-consumer/pom.xml package >origin-offline.log 2>&1
            """;

    private record Project(Path copy, Workbench.Run run) {}

    private Project project(Path root, String owner) throws Exception {
        String id = UUID.randomUUID().toString();
        Path copy = Files.createDirectories(root.resolve("projects").resolve(id));
        Files.writeString(copy.resolve("owner"), owner);
        ParallelProjectDockerTest.mavenFiles(copy, owner);
        Files.createDirectories(copy.resolve("public/src/main/java"));
        Files.writeString(copy.resolve("public/pom.xml"), PROBE);
        Files.writeString(copy.resolve("public/src/main/java/PublicUse.java"),
                "public class PublicUse { org.json.JSONObject value = new org.json.JSONObject(); }");
        for (String manager : List.of("npm", "pnpm")) {
            Path dir = Files.createDirectories(copy.resolve(manager + "-app"));
            Files.writeString(dir.resolve("index.js"), "export const owner = '" + owner + "'");
            Files.writeString(dir.resolve("package.json"), """
                    {"name":"native-build-fixture","private":true,"scripts":{"build":"esbuild index.js --bundle --platform=node --format=cjs --outfile=dist/app.cjs"},"dependencies":{"esbuild":"0.25.5"}}
                    """);
        }
        Files.writeString(copy.resolve("pnpm-app/pnpm-workspace.yaml"), "allowBuilds:\n  esbuild: true\n");
        return new Project(copy, new Workbench.Run(UUID.randomUUID().toString(), UUID.randomUUID().toString(),
                id, RunState.RUNNING, 0, false));
    }

    private static String bash(DockerDevelopmentEnvironment env, Project project, String script) throws Exception {
        var outcome = WorkbenchDockerTest.execute(env, project.run(), "Bash", Map.of("command", script));
        assertEquals(0, outcome.exit(), outcome.err() + " " + outcome.out() + " " + project.copy());
        return outcome.out().strip();
    }

    private static String host(List<String> args) throws Exception {
        var process = new ProcessBuilder(args).redirectErrorStream(true).start();
        try (var io = Executors.newVirtualThreadPerTaskExecutor()) {
            var output = io.submit(() -> new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
            if (!process.waitFor(120, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                throw new AssertionError("宿主验收命令超时：" + args.getFirst());
            }
            String text = output.get(5, TimeUnit.SECONDS);
            assertEquals(0, process.exitValue(), text);
            return text;
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "DF_WORKBENCH_CACHE_FIXTURE", matches = ".+")
    void customRepositoryIdentityAndBytesStayWithTheProject() throws Exception {
        Path root = Path.of(System.getenv("DF_WORKBENCH_CACHE_FIXTURE"));
        var a = project(root, "PrivateAlpha");
        var b = project(root, "PrivateBravo");
        try (var env = new DockerDevelopmentEnvironment(root, JSON, 540);
                var parallel = Executors.newVirtualThreadPerTaskExecutor()) {
            var originA = parallel.submit(() -> bash(env, a, PRIVATE_ORIGIN));
            var originB = parallel.submit(() -> bash(env, b, PRIVATE_ORIGIN));
            originA.get();
            originB.get();
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "DF_WORKBENCH_CACHE_FIXTURE", matches = ".+")
    void coldProjectsUseCentralThroughEgressAndKeepTheirOwnOfflineBuilds() throws Exception {
        Path root = Path.of(System.getenv("DF_WORKBENCH_CACHE_FIXTURE"));
        var a = project(root, "Alpha");
        var b = project(root, "Bravo");
        String cold = """
                set -eu
                folder=/state/cache/maven/org/json/json/20240303
                test ! -e "$folder/json-20240303.jar"
                mvn -B -f public/pom.xml package >public.log 2>&1
                grep -Fq 'Downloaded from delveforge-public-central: https://repo.maven.apache.org/maven2/org/json/json/20240303/json-20240303.jar' public.log
                grep -Fq 'json-20240303.jar>delveforge-public-central=' "$folder/_remote.repositories"
                sha256sum "$folder/json-20240303.jar" | cut -d' ' -f1
                """;
        try (var env = new DockerDevelopmentEnvironment(root, JSON, 540)) {
            String hash = bash(env, a, cold);
            assertEquals(hash, bash(env, b, cold));
            for (var project : List.of(a, b)) {
                var registration = env.registered(project.run().projectId());
                String members = host(List.of("docker", "network", "inspect", "--format",
                        "{{range .Containers}}{{println .Name}}{{end}}", registration.owner() + "-inside"));
                assertEquals(Set.of(registration.container(), registration.owner() + "-gateway",
                                registration.owner() + "-egress"),
                        Set.copyOf(members.lines().filter(name -> !name.isBlank()).toList()));
                bash(env, project, BUILD);
                bash(env, project, "mvn -o -B -ntp -f public/pom.xml package >offline.log 2>&1");
            }
            assertNotEquals(Files.readString(a.copy.resolve("private.sha")), Files.readString(b.copy.resolve("private.sha")));
            bash(env, a, """
                    set -eu
                    printf '\\n<!-- private fixture setting -->\\n' >> "$HOME/.m2/settings.xml"
                    sha256sum "$HOME/.m2/settings.xml" > private-settings.sha
                    """);
            env.maintain(a.run().projectId(), "Restart");
            env.maintain(a.run().projectId(), "Rebuild");
            env.maintain(a.run().projectId(), "Rollback");
            bash(env, a, "sha256sum -c private-settings.sha && mvn -o -B -ntp -f public/pom.xml package >rollback.log 2>&1");
        }
    }

}
