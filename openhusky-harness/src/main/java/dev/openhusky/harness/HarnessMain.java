package dev.openhusky.harness;

import java.util.concurrent.CountDownLatch;

/**
 * CLI entrypoint for launching the standalone OpenHusky Harness workbench daemon.
 *
 * <p>Supported flags: {@code --port}, {@code --host}, {@code --workspace}, {@code --db},
 * {@code --skills-dir}, {@code --mcp-config}, {@code --web-dir}, {@code --os-sandbox}.</p>
 */
public final class HarnessMain {

    private HarnessMain() {}

    public static void main(String[] args) throws Exception {
        HarnessConfig config = HarnessConfig.fromArgsAndEnv(args, System.getenv());
        CountDownLatch shutdown = new CountDownLatch(1);
        try (HarnessServer server = HarnessServer.start(config)) {
            Runtime.getRuntime().addShutdownHook(new Thread(shutdown::countDown, "openhusky-harness-shutdown"));
            System.out.printf("OpenHusky Harness ready at %s (workspace=%s)%n",
                    server.baseUrl(), config.workspaceDir());
            shutdown.await();
        }
    }
}
