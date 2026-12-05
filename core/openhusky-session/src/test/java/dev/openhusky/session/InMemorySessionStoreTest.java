package dev.openhusky.session;

import java.nio.file.Path;

class InMemorySessionStoreTest extends SessionStoreContractTest {

    @Override
    protected SessionStore createStore(Path tempDir) {
        return new InMemorySessionStore();
    }
}
