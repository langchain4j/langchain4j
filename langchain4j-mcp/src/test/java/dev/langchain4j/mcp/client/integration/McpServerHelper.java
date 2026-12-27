package dev.langchain4j.mcp.client.integration;

import static dev.langchain4j.internal.Utils.isNullOrEmpty;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class McpServerHelper {

    private static final Logger log = LoggerFactory.getLogger(McpServerHelper.class);

    private static final int SERVER_START_TIMEOUT_SECONDS = 120;

    /**
     * Initialization timeout for clients of stdio servers started with jbang: the first start of a script
     * resolves its dependencies and compiles it, which can take much longer than the client's default.
     */
    static final Duration STDIO_INITIALIZATION_TIMEOUT = Duration.ofSeconds(120);

    static Process startServerHttp(String scriptName) throws InterruptedException, TimeoutException, IOException {
        return startServerHttp(scriptName, 8080);
    }

    static Process startServerHttp(String scriptName, int port)
            throws InterruptedException, TimeoutException, IOException {
        skipTestsIfJbangNotAvailable();
        if (isPortOpen(port)) {
            // a server left behind by an earlier test class would answer instead of the one started here
            throw new IllegalStateException("Port " + port + " is already in use before starting " + scriptName);
        }
        String path = getPathToScript(scriptName);
        String[] command = new String[] {getJBangCommand(), "--quiet", "run", "-Dquarkus.http.port=" + port, path};
        log.info("Starting the MCP server using command: " + Arrays.toString(command));
        Process process = new ProcessBuilder().command(command).inheritIO().start();
        try {
            waitForPort(process, port, SERVER_START_TIMEOUT_SECONDS);
        } catch (Exception e) {
            destroyProcessTree(process);
            throw e;
        }
        log.info("MCP server has started");
        return process;
    }

    static String getPathToScript(String script) {
        return ClassLoader.getSystemResource(script)
                .getFile()
                .substring(isWindows() ? 1 : 0)
                .replace("/", File.separator);
    }

    static String getJBangCommand() {
        String command = System.getProperty("jbang.command");
        if (isNullOrEmpty(command)) {
            command = isWindows() ? "jbang.cmd" : "jbang";
        }
        return command;
    }

    static void skipTestsIfJbangNotAvailable() {
        String command = getJBangCommand();
        try {
            new ProcessBuilder().command(command, "--version").start().waitFor();
        } catch (Exception e) {
            String message = "jbang is not available (could not execute command '" + command
                    + "', MCP integration tests will be skipped. "
                    + "The command may be overridden via the system property 'jbang.command'";
            log.warn(message, e);
            assumeTrue(false, message);
        }
    }

    private static void waitForPort(Process process, int port, int timeoutSeconds)
            throws InterruptedException, TimeoutException {
        long start = System.currentTimeMillis();
        while (System.currentTimeMillis() - start < timeoutSeconds * 1000L) {
            if (!process.isAlive()) {
                throw new IllegalStateException("The MCP server process exited with code " + process.exitValue()
                        + " before port " + port + " opened");
            }
            if (isPortOpen(port)) {
                return;
            }
            TimeUnit.SECONDS.sleep(1);
        }
        throw new TimeoutException("Port " + port + " did not open within " + timeoutSeconds + " seconds");
    }

    private static boolean isPortOpen(int port) throws InterruptedException {
        HttpClient httpClient =
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port))
                .timeout(Duration.ofSeconds(2))
                .GET()
                .build();
        try {
            httpClient.send(request, HttpResponse.BodyHandlers.discarding());
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    private static boolean isWindows() {
        return System.getProperty("os.name").toLowerCase().contains("windows");
    }

    static void destroyProcessTree(Process process) {
        List<ProcessHandle> descendants = process.descendants().toList();
        descendants.forEach(ProcessHandle::destroyForcibly);
        process.destroyForcibly();
        try {
            // wait until the processes are gone, so the next test class finds the port free
            process.onExit().get(30, TimeUnit.SECONDS);
            for (ProcessHandle descendant : descendants) {
                descendant.onExit().get(30, TimeUnit.SECONDS);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException | TimeoutException e) {
            log.warn("The MCP server process did not exit in time", e);
        }
    }
}
