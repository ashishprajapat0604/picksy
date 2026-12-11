import com.sun.source.util.JavacTask;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;

/**
 * Fast checks that need no Android SDK: every Java source parses, every manifest
 * component has a class, and every engine module the APK packages exists.
 * Logic tests run as JUnit (testDebugUnitTest).
 */
public final class Verify {
    public static void main(String[] args) throws Exception {
        Path android = Path.of(args.length > 0 ? args[0] : "android").toAbsolutePath().normalize();
        List<String> problems = new ArrayList<>();

        List<Path> sources;
        try (Stream<Path> walk = Files.walk(android.resolve("app/src"))) {
            sources = walk.filter(p -> p.toString().endsWith(".java")).sorted().toList();
        }
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
        try (StandardJavaFileManager files = compiler.getStandardFileManager(diagnostics, null, StandardCharsets.UTF_8)) {
            JavacTask task = (JavacTask) compiler.getTask(null, files, diagnostics, List.of("-proc:none"), null,
                    files.getJavaFileObjectsFromPaths(sources));
            task.parse();
        }
        for (Diagnostic<? extends JavaFileObject> d : diagnostics.getDiagnostics()) {
            if (d.getKind() == Diagnostic.Kind.ERROR) problems.add("Syntax: " + d);
        }

        String manifest = Files.readString(android.resolve("app/src/main/AndroidManifest.xml"));
        Matcher component = Pattern.compile("<(?:activity|service)[^>]*android:name=\"\\.(\\w+)\"").matcher(manifest);
        int components = 0;
        while (component.find()) {
            components++;
            if (!Files.isRegularFile(android.resolve("app/src/main/java/com/piksy/app/" + component.group(1) + ".java"))) {
                problems.add("Manifest component without a class: " + component.group(1));
            }
        }

        String prepare = Files.readString(android.resolve("tools/prepare_studio.py"));
        Matcher list = Pattern.compile("SOURCES = \\(([^)]*)\\)", Pattern.DOTALL).matcher(prepare);
        int modules = 0;
        if (!list.find()) problems.add("prepare_studio.py: SOURCES not found");
        else {
            Matcher name = Pattern.compile("\"([\\w.]+\\.py)\"").matcher(list.group(1));
            while (name.find()) {
                modules++;
                if (!Files.isRegularFile(android.getParent().resolve(name.group(1)))) {
                    problems.add("Packaged engine module missing: " + name.group(1));
                }
            }
        }
        if (!Files.isRegularFile(android.resolve("app/src/main/python/mobile_runtime.py"))) {
            problems.add("mobile_runtime.py missing");
        }

        if (!problems.isEmpty()) {
            problems.forEach(System.err::println);
            System.exit(1);
        }
        System.out.printf("Passed: parsed %d Android Java files; %d manifest components and %d engine modules present.%n",
                sources.size(), components, modules);
    }
}
