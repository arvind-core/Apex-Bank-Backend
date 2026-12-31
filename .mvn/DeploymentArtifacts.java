import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Proxy;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.HashSet;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.IntSupplier;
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
    private static final Set<String> STREAM_HANDLERS = Set.of(
            "com/apexbank/modules/account/infrastructure/scheduling/DemandWakeHandler.class",
            "com/apexbank/modules/account/infrastructure/scheduling/WakeRepairHandler.class",
            "com/apexbank/modules/notification/infrastructure/queue/EmailNotificationHandler.class",
            "com/apexbank/modules/notification/infrastructure/queue/TelegramNotificationHandler.class",
            "com/apexbank/modules/notification/infrastructure/queue/EmailPushHandler.class",
            "com/apexbank/modules/notification/infrastructure/queue/TelegramPushHandler.class");
    private static final String STATEMENT_WORKER = "com/apexbank/modules/statement/application/StatementWorker.class";
    private static final String CLEANUP_WORKER =
            "com/apexbank/modules/auth/application/cleanup/ScheduledAuthenticationCleanup.class";
    private static final String CLEANUP_EVENT = "com/apexbank/shared/scheduling/AuthenticationCleanupRequested.class";
    private static final String REQUEST_CLEANUP_WORKER =
            "com/apexbank/modules/account/application/cleanup/ScheduledRequestCleanup.class";
    private static final String REQUEST_CLEANUP_EVENT = "com/apexbank/shared/scheduling/RequestCleanupRequested.class";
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
            require(files.containsKey(HANDLER) && files.containsKey(STATEMENT_WORKER) && files.containsKey(LOAN_COLLECTION)
                    && files.containsKey(CLEANUP_WORKER) && files.containsKey(CLEANUP_EVENT)
                    && files.containsKey(REQUEST_CLEANUP_WORKER) && files.containsKey(REQUEST_CLEANUP_EVENT)
                    && files.containsKey(BRANCH_TRANSFER_EXECUTION) && files.containsKey(BRANCH_DECOMMISSION_EXECUTION)
                    && files.keySet().containsAll(REQUIRED_RESOURCES)
                    && files.keySet().containsAll(STREAM_HANDLERS),
                    "Missing application classes or production resources");
            try (var migrations = Files.list(migrationDirectory)) {
                require(migrations.filter(path -> path.getFileName().toString().endsWith(".sql"))
                        .allMatch(path -> files.containsKey("db/migration/" + path.getFileName())),
                        "Missing database migration");
            }
            for (String dependency : Set.of("spring-boot-", "scheduler-", "lambda-", "sqs-", "sns-", "aws-lambda-java-core-", "postgresql-",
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
                for (String entry : STREAM_HANDLERS.stream().sorted().toList()) {
                    String name = entry.substring(0, entry.length() - ".class".length()).replace('/', '.');
                    contract.cast(loader.loadClass(name).getConstructor().newInstance());
                    System.out.println("Loaded packaged Lambda worker " + name);
                }
                verifyScheduledEvents(loader, contract);
                verifyStatementAttachment(loader);
            } catch (ReflectiveOperationException | LinkageError | ClassCastException failure) {
                throw new IOException("Could not exercise packaged Lambda scheduled jobs and notification code", failure);
            }
        } finally {
            for (Path library : libraries) {
                Files.deleteIfExists(library);
            }
            Files.delete(temporary);
        }
    }

    private static void verifyScheduledEvents(ClassLoader loader, Class<?> contract)
            throws ReflectiveOperationException, IOException {
        var application = loader.loadClass("org.springframework.context.support.GenericApplicationContext")
                .getConstructor().newInstance();
        var listener = loader.loadClass("org.springframework.context.ApplicationListener");
        var payloadEvent = loader.loadClass("org.springframework.context.PayloadApplicationEvent");
        var statementJob = loader.loadClass("com.apexbank.shared.scheduling.StatementJobRequested");
        var cleanupEvent = loader.loadClass(CLEANUP_EVENT.substring(0, CLEANUP_EVENT.length() - 6).replace('/', '.'));
        var cleanupWorker = loader.loadClass(CLEANUP_WORKER.substring(0, CLEANUP_WORKER.length() - 6).replace('/', '.'));
        cleanupWorker.getMethod("process", cleanupEvent);
        var requestCleanupEvent = loader.loadClass("com.apexbank.shared.scheduling.RequestCleanupRequested");
        var requestCleanupWorker = loader.loadClass("com.apexbank.modules.account.application.cleanup.ScheduledRequestCleanup");
        requestCleanupWorker.getMethod("process", requestCleanupEvent);
        var received = new ArrayList<String>();
        var cleanupBudgets = new ArrayList<Integer>();
        var requestCleanupBudgets = new ArrayList<Integer>();
        Object observe = Proxy.newProxyInstance(loader, new Class<?>[] {listener}, (proxy, method, args) -> {
            return switch (method.getName()) {
                case "onApplicationEvent" -> {
                    if (payloadEvent.isInstance(args[0])) {
                        Object payload = payloadEvent.getMethod("getPayload").invoke(args[0]);
                        if (statementJob.isInstance(payload)) {
                            received.add(statementJob.getMethod("kind").invoke(payload).toString());
                        }
                        if (cleanupEvent.isInstance(payload)) {
                            var remaining = (IntSupplier) cleanupEvent.getMethod("remainingMillis").invoke(payload);
                            cleanupBudgets.add(remaining.getAsInt());
                        }
                        if (requestCleanupEvent.isInstance(payload)) {
                            var remaining = (IntSupplier) requestCleanupEvent.getMethod("remainingMillis").invoke(payload);
                            requestCleanupBudgets.add(remaining.getAsInt());
                        }
                    }
                    yield null;
                }
                case "supportsAsyncExecution" -> true;
                case "hashCode" -> System.identityHashCode(proxy);
                case "equals" -> proxy == args[0];
                case "toString" -> "Packaged scheduled job event probe";
                default -> null;
            };
        });
        application.getClass().getMethod("addApplicationListener", listener).invoke(application, observe);
        application.getClass().getMethod("refresh").invoke(application);
        try {
            var handlerClass = loader.loadClass(HANDLER.substring(0, HANDLER.length() - 6).replace('/', '.'));
            var handler = handlerClass.getConstructor().newInstance();
            var contextField = handlerClass.getDeclaredField("applicationContext");
            contextField.setAccessible(true);
            contextField.set(handler, application);
            var context = loader.loadClass("com.amazonaws.services.lambda.runtime.Context");
            Object budget = Proxy.newProxyInstance(loader, new Class<?>[] {context}, (proxy, method, args) -> 90_000);
            var invoke = contract.getMethod("handleRequest", InputStream.class, OutputStream.class, context);
            for (String kind : List.of("GENERATION", "MAINTENANCE")) {
                byte[] event = ("{\"type\":\"STATEMENT_" + kind + "\"}").getBytes(java.nio.charset.StandardCharsets.US_ASCII);
                var result = new ByteArrayOutputStream();
                invoke.invoke(handler, new ByteArrayInputStream(event), result, budget);
                require("null".equals(result.toString(java.nio.charset.StandardCharsets.US_ASCII)),
                        "Invalid packaged statement job response");
            }
            require(received.equals(List.of("GENERATION", "MAINTENANCE")), "Packaged statement job dispatch failed");
            System.out.println("Dispatched packaged statement events with an isolated application context");
            byte[] cleanup = "{\"type\":\"AUTHENTICATION_CLEANUP\"}".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
            var result = new ByteArrayOutputStream();
            invoke.invoke(handler, new ByteArrayInputStream(cleanup), result, budget);
            require("null".equals(result.toString(java.nio.charset.StandardCharsets.US_ASCII))
                    && cleanupBudgets.equals(List.of(90_000)), "Packaged authentication cleanup dispatch failed");
            System.out.println("Dispatched packaged authentication cleanup event with an isolated application context");
            byte[] requestCleanup = "{\"type\":\"REQUEST_CLEANUP\"}".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
            result.reset();
            invoke.invoke(handler, new ByteArrayInputStream(requestCleanup), result, budget);
            require("null".equals(result.toString(java.nio.charset.StandardCharsets.US_ASCII))
                    && requestCleanupBudgets.equals(List.of(90_000)) && cleanupBudgets.equals(List.of(90_000)),
                    "Packaged request cleanup dispatch failed");
            System.out.println("Dispatched packaged request cleanup event with an isolated application context");
        } finally {
            application.getClass().getMethod("close").invoke(application);
        }
    }

    private static void verifyStatementAttachment(ClassLoader loader) throws ReflectiveOperationException, IOException {
        var thread = Thread.currentThread();
        var prior = thread.getContextClassLoader();
        thread.setContextClassLoader(loader);
        try {
            var formats = loader.loadClass("com.apexbank.modules.statement.domain.StatementRequest$Format");
            var directions = loader.loadClass("com.apexbank.modules.statement.domain.StatementRequest$Direction");
            var reportType = loader.loadClass("com.apexbank.modules.statement.domain.StatementReport");
            var day = LocalDate.of(2026, 1, 1);
            var report = reportType.getConstructor(UUID.class, formats, LocalDate.class, LocalDate.class, Instant.class,
                    directions, int.class).newInstance(UUID.randomUUID(), formats.getField("PDF").get(null),
                    day, day.plusDays(1), Instant.parse("2026-01-01T12:00:00Z"), directions.getField("ALL").get(null), 1);
            var render = loader.loadClass("com.apexbank.modules.statement.infrastructure.StatementFiles")
                    .getMethod("render", reportType, Consumer.class);
            Consumer<Consumer<?>> empty = sink -> {};
            byte[] file = (byte[]) render.invoke(null, report, empty);
            var parser = loader.loadClass("org.apache.pdfbox.Loader");
            var pdf = parser.getMethod("loadPDF", byte[].class).invoke(null, (Object) file);
            try {
                require(pdf.getClass().getMethod("getNumberOfPages").invoke(pdf).equals(1),
                        "Packaged statement PDF could not be parsed");
            } finally {
                pdf.getClass().getMethod("close").invoke(pdf);
            }

            var implementation = loader.loadClass("org.springframework.mail.javamail.JavaMailSenderImpl")
                    .getConstructor().newInstance();
            var smtp = loader.loadClass("com.apexbank.shared.email.SmtpAttachmentEmailSender");
            var constructor = smtp.getDeclaredConstructor(loader.loadClass("org.springframework.mail.javamail.JavaMailSender"),
                    String.class, boolean.class);
            constructor.setAccessible(true);
            var adapter = constructor.newInstance(implementation, "bank@example.test", false);
            var prepare = smtp.getDeclaredMethod("prepare", String.class, String.class, String.class, byte[].class);
            prepare.setAccessible(true);
            Object mime = prepare.invoke(adapter, "customer@example.test", "apex-bank-statement.pdf", "application/pdf", file);
            var wire = new ByteArrayOutputStream();
            mime.getClass().getMethod("writeTo", OutputStream.class).invoke(mime, wire);
            Object parsed = implementation.getClass().getMethod("createMimeMessage", InputStream.class)
                    .invoke(implementation, new ByteArrayInputStream(wire.toByteArray()));
            Object parts = parsed.getClass().getMethod("getContent").invoke(parsed);
            int count = (int) parts.getClass().getMethod("getCount").invoke(parts);
            Object attachment = parts.getClass().getMethod("getBodyPart", int.class).invoke(parts, count - 1);
            require("apex-bank-statement.pdf".equals(attachment.getClass().getMethod("getFileName").invoke(attachment)),
                    "Packaged statement attachment filename is invalid");
            try (var input = (InputStream) attachment.getClass().getMethod("getInputStream").invoke(attachment)) {
                require(Arrays.equals(file, input.readAllBytes()), "Packaged statement attachment bytes were altered");
            }
            System.out.println("Verified packaged statement PDF and MIME attachment bytes");
        } finally {
            thread.setContextClassLoader(prior);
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
