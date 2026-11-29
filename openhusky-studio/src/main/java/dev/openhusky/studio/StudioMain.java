package dev.openhusky.studio;

import java.util.concurrent.CountDownLatch;

/**
 * CLI entrypoint for launching the standalone OpenHusky Studio workbench daemon.
 *
 * <p>Supported flags: {@code --port}, {@code --host}, {@code --workspace}, {@code --db},
 * {@code --skills-dir}, {@code --mcp-config}, {@code --web-dir}, {@code --os-sandbox}.</p>
 */
public final class StudioMain {

    private StudioMain() {}

    public static void main(String[] args) throws Exception {
        StudioConfig config = StudioConfig.fromArgsAndEnv(args, System.getenv());
        CountDownLatch shutdown = new CountDownLatch(1);
        try (StudioServer server = StudioServer.start(config)) {
            Runtime.getRuntime().addShutdownHook(new Thread(shutdown::countDown, "openhusky-studio-shutdown"));
            System.out.printf("OpenHusky Studio ready at %s (workspace=%s)%n",
                    server.baseUrl(), config.workspaceDir());
            shutdown.await();
        }
    }
}
