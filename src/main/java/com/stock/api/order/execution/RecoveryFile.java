package com.stock.api.order.execution;

import com.stock.api.order.execution.ExecutionRecovery.Alert;
import com.stock.api.order.execution.KisExecutions.Scope;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;
import static java.nio.file.StandardOpenOption.CREATE;
import static java.nio.file.StandardOpenOption.WRITE;

/** Single writer in a private, persistent directory. Never store raw responses or account numbers. */
final class RecoveryFile implements AutoCloseable {
    record Checkpoint(int version, Scope scope, List<ExecutionReconciler.History> histories, List<Alert> pending) {}

    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES)
            .build();

    private final Path path;
    private final FileChannel owner;

    RecoveryFile(Path path) throws IOException {
        this.path = path.toAbsolutePath();
        owner = FileChannel.open(this.path.resolveSibling(this.path.getFileName() + ".lock"), CREATE, WRITE);
        try {
            if (owner.tryLock() == null) throw new IllegalStateException("Recovery file in use");
        } catch (IOException | RuntimeException ex) {
            owner.close();
            throw new IllegalStateException("Cannot lock recovery file");
        }
    }

    Checkpoint read(Scope scope) throws IOException {
        if (Files.notExists(path)) return new Checkpoint(1, scope, List.of(), List.of());
        var data = JSON.treeToValue(JSON.readTree(Files.readAllBytes(path)), Checkpoint.class);
        if (data.version() != 1 || !scope.equals(data.scope())) throw new IllegalStateException("Invalid recovery file");
        return data;
    }

    void save(Checkpoint data) throws IOException {
        var bytes = ByteBuffer.wrap(JSON.writeValueAsBytes(data));
        Path temp = Files.createTempFile(path.getParent(), ".execution-", ".tmp");
        try {
            try (var file = FileChannel.open(temp, WRITE)) {
                while (bytes.hasRemaining()) file.write(bytes);
                file.force(true);
            }
            Files.move(temp, path, ATOMIC_MOVE, REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    @Override public void close() throws IOException {
        owner.close();
    }
}
