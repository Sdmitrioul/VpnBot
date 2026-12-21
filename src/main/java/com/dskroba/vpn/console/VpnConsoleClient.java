package com.dskroba.vpn.console;

import com.dskroba.vpn.configuration.DatabaseConfiguration;
import com.dskroba.vpn.configuration.VpnConfiguration;
import com.dskroba.vpn.exception.InitializationException;
import com.dskroba.vpn.principal.PrincipalRepositoryDAO;
import com.dskroba.vpn.principal.PrincipalServiceImpl;
import com.dskroba.vpn.service.VpnConfigService;
import com.dskroba.vpn.utils.Configuration;
import com.dskroba.vpn.utils.VpnUtils;
import org.springframework.boot.Banner;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.context.event.ApplicationEnvironmentPreparedEvent;
import org.springframework.context.ApplicationEvent;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.EnumerablePropertySource;
import org.springframework.core.env.PropertySource;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Optional;

import static com.dskroba.vpn.type.ContentType.CONF;
import static com.dskroba.vpn.type.ContentType.PNG;

/**
 * Console client that adds a WireGuard device configuration the same way the web UI does ({@link VpnConfigService}):
 * <ol>
 *     <li>appends a peer block to the server configuration file and reloads the interface;</li>
 *     <li>stores the configuration in the principal DB, so it is listed in the web UI;</li>
 *     <li>writes the client {@code .conf} and QR {@code .png} files locally.</li>
 * </ol>
 * The web server is not started. RocksDB lets a single process open the database, so the application must be
 * stopped while this client runs.
 * <p>
 * Note: this class must not carry Spring stereotype annotations, the application scans the whole
 * {@code com.dskroba.vpn} package.
 */
public final class VpnConsoleClient {
    private static final int OK = 0;
    private static final int ERROR = 1;
    private static final int USAGE_ERROR = 2;

    private static final String USAGE = """
            Usage:
              java -Dinstance.conf=<file1>;<file2> -jar wireguard-vpn-console.jar <config-name> [options]

            Arguments:
              <config-name>          Device configuration name (letters, digits, '_' or '-')

            Options:
              -o, --out <dir>        Directory for <config-name>.conf and <config-name>.png
                                     (default: current directory)
              -h, --help             Show this help

            The application must be stopped while the client runs: the database can be opened by one process only.
            """;

    private static final PrintStream out = System.out;
    private static final PrintStream err = System.err;

    private final VpnConfigService configService;

    private VpnConsoleClient(VpnConfigService configService) {
        this.configService = configService;
    }

    public static void main(String[] args) {
        System.exit(run(args));
    }

    private static int run(String[] args) {
        Arguments arguments;
        try {
            arguments = Arguments.parse(args);
        } catch (IllegalArgumentException e) {
            err.println("Error: " + e.getMessage());
            err.println();
            err.print(USAGE);
            return USAGE_ERROR;
        }
        if (arguments == null) {
            out.print(USAGE);
            return OK;
        }

        try {
            arguments.checkOutputFiles();
        } catch (ConsoleException e) {
            err.println("Error: " + e.getMessage());
            return ERROR;
        }

        quietLoggingByDefault();

        ConfigurableApplicationContext context;
        try {
            context = startContext();
        } catch (RuntimeException e) {
            err.println("Error: unable to start: " + describeStartupFailure(e));
            return ERROR;
        }

        try (context) {
            new VpnConsoleClient(context.getBean(VpnConfigService.class)).addConfiguration(arguments);
            return OK;
        } catch (ConsoleException | VpnConfigService.ConfigException e) {
            err.println("Error: " + e.getMessage());
            return ERROR;
        } catch (RuntimeException e) {
            err.println("Error: " + e.getMessage());
            e.printStackTrace(err);
            return ERROR;
        }
    }

    /**
     * Starts only the beans needed to manage VPN configurations, reusing the application's configuration classes
     * and application.yaml property binding. The web server is not created.
     */
    private static ConfigurableApplicationContext startContext() {
        return new SpringApplicationBuilder(
                DatabaseConfiguration.class,
                VpnConfiguration.class,
                PrincipalRepositoryDAO.class,
                PrincipalServiceImpl.class)
                .web(WebApplicationType.NONE)
                .bannerMode(Banner.Mode.OFF)
                .logStartupInfo(false)
                .registerShutdownHook(true)
                // Same -Dinstance.conf properties as the application. Loaded once logging is configured;
                // system properties are read lazily, so they are visible to properties binding.
                .listeners((ApplicationEvent event) -> {
                    if (event instanceof ApplicationEnvironmentPreparedEvent prepared) {
                        Configuration.loadGlobalProperties();
                        checkApplicationPropertiesResolved(prepared.getEnvironment());
                    }
                })
                .run();
    }

    /**
     * Properties binding keeps unresolved placeholders as is (e.g. "${VPN_PUBLIC_KEY}"), which passes validation.
     * Fail before the DB is opened or the server configuration is changed.
     */
    private static void checkApplicationPropertiesResolved(ConfigurableEnvironment environment) {
        for (PropertySource<?> source : environment.getPropertySources()) {
            if (!(source instanceof EnumerablePropertySource<?> enumerable)) {
                continue;
            }
            for (String name : enumerable.getPropertyNames()) {
                if (!name.startsWith("application.")) {
                    continue;
                }
                try {
                    environment.getProperty(name);
                } catch (IllegalArgumentException e) {
                    throw new ConsoleException("Property %s is not configured: %s".formatted(name, e.getMessage()));
                }
            }
        }
    }

    private void addConfiguration(Arguments arguments) {
        String name = arguments.configurationName();
        out.printf("Adding device '%s'...%n", name);
        VpnConfigService.ConfigDetails configuration = configService.create(name);
        out.println("Server configuration updated, configuration saved to DB.");

        writeFile(arguments.confFile(), configuration.conf());
        writeFile(arguments.pngFile(), configuration.png());
        out.println("Client configuration: " + arguments.confFile().toAbsolutePath());
        out.println("QR code:              " + arguments.pngFile().toAbsolutePath());
        out.println("Treat this configuration as password.");
    }

    private static void writeFile(Path file, byte[] content) {
        try {
            Files.write(file, content, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
            try {
                Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
            } catch (UnsupportedOperationException ignored) {
                // Non-POSIX file system
            }
        } catch (IOException e) {
            throw new ConsoleException("Unable to write %s: %s. Configuration is saved, it can be downloaded from the web UI."
                    .formatted(file, e.getMessage()));
        }
    }

    /**
     * Console output should contain only client messages (all failures are reported by the client itself);
     * can be overridden, e.g. -Dlogging.level.com.dskroba=INFO.
     */
    private static void quietLoggingByDefault() {
        System.getProperties().putIfAbsent("logging.level.root", "ERROR");
        System.getProperties().putIfAbsent("logging.level.com.dskroba", "OFF");
        // Startup failures are reported by the client itself
        System.getProperties().putIfAbsent("logging.level.org.springframework.boot.SpringApplication", "OFF");
    }

    private static String describeStartupFailure(Throwable e) {
        Throwable rootCause = e;
        boolean storageFailure = false;
        for (Throwable current = e; current != null; current = current.getCause()) {
            if (current instanceof InitializationException) {
                storageFailure = true;
            }
            rootCause = current;
        }
        String message = Optional.ofNullable(rootCause.getMessage()).orElse(rootCause.getClass().getName());
        if (storageFailure) {
            return message + System.lineSeparator()
                    + "Unable to open the database. If the application is running, stop it first: "
                    + "the database can be opened by one process only.";
        }
        return message;
    }

    private record Arguments(String configurationName, Path outputDirectory) {
        /**
         * @return parsed arguments or {@code null} when help is requested
         */
        static Arguments parse(String[] args) {
            String name = null;
            Path outputDirectory = Paths.get("");
            for (int i = 0; i < args.length; i++) {
                String arg = args[i];
                switch (arg) {
                    case "-h", "--help" -> {
                        return null;
                    }
                    case "-o", "--out" -> outputDirectory = Paths.get(value(args, ++i, arg));
                    default -> {
                        if (arg.startsWith("-")) {
                            throw new IllegalArgumentException("Unknown option " + arg);
                        }
                        if (name != null) {
                            throw new IllegalArgumentException("Only one configuration name is allowed");
                        }
                        name = arg.strip();
                    }
                }
            }
            if (name == null) {
                throw new IllegalArgumentException("Configuration name is required");
            }
            if (!VpnUtils.isValidConfigurationName(name)) {
                throw new IllegalArgumentException("Name could contain only letters, digits, '_' or '-': " + name);
            }
            return new Arguments(name, outputDirectory);
        }

        private static String value(String[] args, int index, String option) {
            if (index >= args.length || args[index].isBlank()) {
                throw new IllegalArgumentException("Option " + option + " requires a value");
            }
            return args[index];
        }

        Path confFile() {
            return outputDirectory.resolve(configurationName + CONF.filenameExtension());
        }

        Path pngFile() {
            return outputDirectory.resolve(configurationName + PNG.filenameExtension());
        }

        /**
         * Checked before anything is changed on the server or in DB.
         */
        void checkOutputFiles() {
            try {
                Files.createDirectories(outputDirectory.toAbsolutePath());
            } catch (IOException e) {
                throw new ConsoleException("Unable to create output directory %s: %s".formatted(outputDirectory, e.getMessage()));
            }
            if (!Files.isWritable(outputDirectory.toAbsolutePath())) {
                throw new ConsoleException("Output directory is not writable: " + outputDirectory.toAbsolutePath());
            }
            for (Path file : List.of(confFile(), pngFile())) {
                if (Files.exists(file)) {
                    throw new ConsoleException("File already exists: " + file.toAbsolutePath());
                }
            }
        }
    }

    private static final class ConsoleException extends RuntimeException {
        ConsoleException(String message) {
            super(message);
        }
    }
}
