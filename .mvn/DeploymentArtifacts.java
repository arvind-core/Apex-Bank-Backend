import java.io.IOException;
import java.io.OutputStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Set;
import java.util.TreeMap;
import java.util.jar.JarFile;
import java.util.zip.CRC32;
import java.util.zip.CheckedInputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/** Runs at Maven package time with the build JDK. No application dependencies are required. */
class DeploymentArtifacts {
    private static final String CLASSES = "BOOT-INF/classes/";
    private static final String LIBS = "BOOT-INF/lib/";
    private static final String MAIN = "com.apexbank.ApexBankBackendApplication";
    private static final String HANDLER =
            "com/apexbank/modules/account/infrastructure/scheduling/ScheduledJobsHandler.class";
    private static final Set<String> NOTIFICATION_HANDLERS = Set.of(
            "com/apexbank/modules/notification/infrastructure/queue/EmailNotificationHandler.class",
            "com/apexbank/modules/notification/infrastructure/queue/TelegramNotificationHandler.class");
    private static final String LOAN_COLLECTION = "com/apexbank/modules/loan/application/LoanCollection.class";
    private static final String BRANCH_TRANSFER_EXECUTION =
            "com/apexbank/modules/account/application/branchtransfer/BranchTransferExecution.class";
    private static final String BRANCH_DECOMMISSION_EXECUTION =
            "com/apexbank/modules/organization/application/decommission/BranchDecommissionExecution.class";
    private static final Set<String> REQUIRED_RESOURCES = Set.of("application.yml", "application-prod.yml",
            "logback-spring.xml", "redis/login-rate-limit.lua", "redis/otp-rate-limit.lua",
            "redis/refresh-token-state.lua", "redis/debit-card-pin-attempts.lua");
    private static final Set<String> BOOT_METADATA = Set.of("META-INF/MANIFEST.MF", "META-INF/BOOT.SF",
            "META-INF/maven/com.apexbank/apex-bank-backend/pom.xml",
            "META-INF/maven/com.apexbank/apex-bank-backend/pom.properties",
            "META-INF/spring-configuration-metadata.json", "META-INF/services/java.nio.file.spi.FileSystemProvider",
            "BOOT-INF/classpath.idx", "BOOT-INF/layers.idx");

    public static void main(String[] args) throws IOException {
        Path httpJar = Path.of(args[0]);
        Path lambdaZip = Path.of(args[1]);
        Path migrationDirectory = Path.of(args[2]);

        try (var boot = new JarFile(httpJar.toFile())) {
            var manifest = boot.getManifest().getMainAttributes();
            require("org.springframework.boot.loader.launch.JarLauncher".equals(manifest.getValue("Main-Class"))
                    && MAIN.equals(manifest.getValue("Start-Class")), "Invalid executable HTTP JAR");
            var files = lambdaEntries(boot);
            require(files.containsKey(HANDLER) && files.containsKey(LOAN_COLLECTION)
                    && files.containsKey(BRANCH_TRANSFER_EXECUTION) && files.containsKey(BRANCH_DECOMMISSION_EXECUTION)
                    && files.keySet().containsAll(REQUIRED_RESOURCES)
                    && files.keySet().containsAll(NOTIFICATION_HANDLERS),
                    "Missing application classes or production resources");
            try (var migrations = Files.list(migrationDirectory)) {
                require(migrations.filter(path -> path.getFileName().toString().endsWith(".sql"))
                        .allMatch(path -> files.containsKey("db/migration/" + path.getFileName())),
                        "Missing database migration");
            }
            for (String dependency : Set.of("spring-boot-", "scheduler-", "sns-", "aws-lambda-java-core-", "postgresql-",
                    "flyway-core-", "flyway-database-postgresql-")) {
                require(files.keySet().stream().anyMatch(path -> path.startsWith("lib/" + dependency)),
                        "Missing Lambda runtime dependency: " + dependency);
            }
            require(files.containsKey(MAIN.replace('.', '/') + ".class"), "Missing application entry point");

            var temporary = Files.createTempFile(lambdaZip.toAbsolutePath().getParent(), "scheduled-jobs-", ".tmp");
            long extractedSize;
            try {
                try (var output = new ZipOutputStream(Files.newOutputStream(temporary))) {
                    for (var file : files.entrySet()) {
                        var entry = new ZipEntry(file.getKey());
                        entry.setTimeLocal(LocalDateTime.of(1980, 1, 1, 0, 0));
                        output.putNextEntry(entry);
                        try (var input = boot.getInputStream(file.getValue())) {
                            input.transferTo(output);
                        }
                        output.closeEntry();
                    }
                }
                extractedSize = verifyZip(temporary, files);
                Files.move(temporary, lambdaZip, StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(temporary);
            }
            System.out.printf("Verified %s (%d bytes)%n", httpJar.getFileName(), Files.size(httpJar));
            System.out.printf("Verified %s (%d bytes compressed, %d bytes extracted)%n",
                    lambdaZip.getFileName(), Files.size(lambdaZip), extractedSize);
            if (args.length == 4 && "--load-workers".equals(args[3])) {
                verifyWorkerLoading(lambdaZip);
            }
        }
    }

    private static void verifyWorkerLoading(Path archive) throws IOException {
        Path temporary = Files.createTempDirectory(archive.toAbsolutePath().getParent(), "worker-libs-");
        var libraries = new ArrayList<Path>();
        try (var zip = new ZipFile(archive.toFile())) {
            var urls = new ArrayList<URL>();
            urls.add(archive.toAbsolutePath().toUri().toURL());
            for (var entry : zip.stream().filter(file -> file.getName().startsWith("lib/")).toList()) {
                Path target = temporary.resolve(Path.of(entry.getName()).getFileName());
                libraries.add(target);
                try (var input = zip.getInputStream(entry)) {
                    Files.copy(input, target);
                }
                urls.add(target.toUri().toURL());
            }
            try (var loader = new URLClassLoader(urls.toArray(URL[]::new), ClassLoader.getPlatformClassLoader())) {
                Class<?> contract = loader.loadClass("com.amazonaws.services.lambda.runtime.RequestStreamHandler");
                for (String entry : NOTIFICATION_HANDLERS.stream().sorted().toList()) {
                    String name = entry.substring(0, entry.length() - ".class".length()).replace('/', '.');
                    contract.cast(loader.loadClass(name).getConstructor().newInstance());
                    System.out.println("Loaded packaged Lambda worker " + name);
                }
            } catch (ReflectiveOperationException | LinkageError | ClassCastException failure) {
                throw new IOException("Could not load packaged notification Lambda workers", failure);
            }
        } finally {
            for (Path library : libraries) {
                Files.deleteIfExists(library);
            }
            Files.delete(temporary);
        }
    }

    private static TreeMap<String, ZipEntry> lambdaEntries(JarFile boot) throws IOException {
        var files = new TreeMap<String, ZipEntry>();
        var names = new HashSet<String>();
        var entries = boot.entries();
        while (entries.hasMoreElements()) {
            var entry = entries.nextElement();
            String name = entry.getName();
            require(names.add(name) && !name.startsWith("/") && !name.contains("\\")
                    && !name.startsWith("../") && !name.contains("/../"),
                    "Invalid or duplicate HTTP archive entry");
            if (entry.isDirectory()) {
                continue;
            }
            if (name.startsWith(CLASSES)) {
                String relative = name.substring(CLASSES.length());
                require(applicationResource(relative), "Forbidden application resource in HTTP JAR");
                files.put(relative, entry);
            } else if (name.startsWith(LIBS)) {
                String library = name.substring(LIBS.length());
                require(library.matches("[A-Za-z0-9_.+-]+\\.jar")
                        && !library.contains("-test-") && !library.startsWith("testcontainers-")
                        && !library.startsWith("junit-"), "Invalid deployment library");
                files.put("lib/" + library, entry);
            } else {
                require(BOOT_METADATA.contains(name) || name.matches("org/springframework/boot/loader/[\\w/$-]+\\.class"),
                        "Forbidden resource at HTTP archive root");
            }
            verifyEntry(boot, entry);
        }
        return files;
    }

    private static boolean applicationResource(String name) {
        return REQUIRED_RESOURCES.contains(name) || name.equals("META-INF/spring-configuration-metadata.json")
                || name.matches("com/apexbank/[\\w/$-]+\\.class")
                || name.matches("db/migration/[^/]+\\.sql") || name.matches("redis/[\\w-]+\\.lua");
    }

    private static long verifyZip(Path archive, TreeMap<String, ZipEntry> expected) throws IOException {
        try (var zip = new ZipFile(archive.toFile())) {
            var names = new HashSet<String>();
            long size = 0;
            var entries = zip.entries();
            while (entries.hasMoreElements()) {
                var entry = entries.nextElement();
                var source = expected.get(entry.getName());
                require(names.add(entry.getName()) && source != null
                        && source.getSize() == entry.getSize() && source.getCrc() == entry.getCrc(),
                        "Unexpected Lambda archive entry");
                size += verifyEntry(zip, entry);
            }
            require(names.equals(expected.keySet()), "Incomplete Lambda archive");
            return size;
        }
    }

    private static long verifyEntry(ZipFile zip, ZipEntry entry) throws IOException {
        try (var checked = new CheckedInputStream(zip.getInputStream(entry), new CRC32())) {
            long size = checked.transferTo(OutputStream.nullOutputStream());
            require(size == entry.getSize() && checked.getChecksum().getValue() == entry.getCrc(),
                    "Corrupt deployment archive");
            return size;
        }
    }

    private static void require(boolean condition, String message) throws IOException {
        if (!condition) {
            throw new IOException(message);
        }
    }
}
