package io.github.synapse4j.mcp.stdio;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;

import org.jspecify.annotations.Nullable;

import io.github.synapse4j.mcp.McpConfig;
import io.github.synapse4j.mcp.McpException;
import io.github.synapse4j.mcp.McpTransport;
import lombok.NonNull;
import lombok.extern.java.Log;

/**
 * An {@link McpTransport} speaking MCP over the standard input and output of a server process it
 * starts.
 *
 * <p>
 * The command and its arguments come from the configuration, started with the application's own
 * environment plus the configured additions. Each JSON-RPC message is one line in each direction.
 * Sends are queued to one writer thread and return futures that complete after the line is flushed,
 * so a caller never blocks on a slow pipe; a reader thread hands each bounded line the process
 * writes to stdout to the handler. The process's stderr is drained to the logger at
 * {@code FINE}, so a chatty server cannot block on a full pipe and cannot pollute the protocol
 * stream. Lines longer than {@link McpConfig#getMaxMessageBytes()} fail the transport with a
 * bounded {@link McpException}. When the process closes its output while the transport is still
 * open, the handler is told through {@link Handler#onFailure(Throwable)}; closing the transport
 * closes stdin, terminates the process and ends the reader, writer and stderr threads.
 */
@Log
public class StdioTransport implements McpTransport {

    /** The executable to start. */
    private final String command;

    /** The arguments passed to the executable. */
    private final List<String> args;

    /** Extra environment entries laid over the inherited environment. */
    private final Map<String, String> environment;

    /** The largest line accepted from the process, in UTF-8 bytes. */
    private final int maxMessageBytes;

    /** Serializes process start/close and queue admission. */
    private final Object stateLock = new Object();

    /** Messages waiting for the writer thread, in send order. */
    private final BlockingQueue<Outgoing> outgoing = new LinkedBlockingQueue<>();

    private final AtomicBoolean started = new AtomicBoolean();

    private final AtomicBoolean closed = new AtomicBoolean();

    private volatile @Nullable Handler handler;

    private volatile @Nullable Process process;

    private volatile @Nullable Thread writerThread;

    private volatile @Nullable Thread readerThread;

    private volatile @Nullable Thread errorThread;

    /**
     * Builds a transport for the configured command.
     *
     * @param config the server configuration, carrying the executable, arguments, environment and
     *                   message budget; never {@code null}
     * @throws IllegalArgumentException if {@code config.command} is missing or blank, the name is
     *                                      blank, or the message budget is not positive
     */
    public StdioTransport(@NonNull McpConfig config) {
        String configured = config.getCommand();
        if (configured == null || configured.isBlank()) {
            throw new IllegalArgumentException("McpConfig.command is required for a stdio MCP connection");
        }
        if (config.getName().isBlank()) {
            throw new IllegalArgumentException("McpConfig.name must not be blank");
        }
        if (config.getMaxMessageBytes() <= 0) {
            throw new IllegalArgumentException("McpConfig.maxMessageBytes must be positive");
        }
        this.command = configured;
        this.args = List.copyOf(config.getArgs());
        this.environment = Map.copyOf(config.getEnvironment());
        this.maxMessageBytes = config.getMaxMessageBytes();
    }

    /**
     * Starts the server process and its reader, writer and stderr threads.
     *
     * @param handler the receiver of incoming messages; never {@code null}
     * @throws McpException if the process cannot be started
     */
    @Override
    public void start(Handler handler) {
        if (!started.compareAndSet(false, true)) {
            throw new IllegalStateException("this MCP transport has already started");
        }
        if (closed.get()) {
            throw new McpException("The MCP transport is closed");
        }
        this.handler = handler;
        List<String> commandLine = new ArrayList<>();
        commandLine.add(command);
        commandLine.addAll(args);
        ProcessBuilder builder = new ProcessBuilder(commandLine);
        builder.environment().putAll(environment);
        Process launched;
        try {
            launched = builder.start();
        } catch (IOException failure) {
            throw new McpException("Starting the MCP server process \"" + command + "\" failed", failure);
        }
        Thread reader = Thread.ofVirtual().name("mcp-stdio-reader").unstarted(() -> read(handler, launched));
        Thread errors = Thread.ofVirtual().name("mcp-stdio-stderr").unstarted(() -> drainErrors(launched));
        Thread writer = Thread.ofVirtual().name("mcp-stdio-writer").unstarted(() -> writeLoop(handler, launched));
        process = launched;
        readerThread = reader;
        errorThread = errors;
        writerThread = writer;
        if (closed.get()) {
            terminate(launched, reader, errors, writer);
            return;
        }
        writer.start();
        reader.start();
        errors.start();
        if (closed.get()) {
            terminate(launched, reader, errors, writer);
        }
    }

    /**
     * Enqueues one JSON-RPC message as a line for the writer thread and returns at once.
     *
     * @param message   the JSON text of the message; never {@code null}
     * @param requestId the JSON-RPC id for a request, or {@code null} for a notification or response
     * @return a future completing when the line was flushed, or exceptionally if the write failed or
     *         the transport closed; never {@code null}
     * @throws McpException if the transport is closed or not started
     */
    @Override
    public CompletableFuture<Void> send(String message, @Nullable String requestId) {
        synchronized (stateLock) {
            if (closed.get()) {
                throw new McpException("The MCP transport is closed");
            }
            if (process == null) {
                throw new McpException("The MCP transport is not open");
            }
            Outgoing item = new Outgoing(message);
            outgoing.add(item);
            return item.future;
        }
    }

    /**
     * {@inheritDoc}
     *
     * <p>
     * Marks the transport closed, interrupts its threads, terminates the process and fails every
     * queued or pending send.
     */
    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        synchronized (stateLock) {
            Thread writer = writerThread;
            Thread reader = readerThread;
            Thread errors = errorThread;
            Process current = process;
            if (writer != null) {
                writer.interrupt();
            }
            if (reader != null) {
                reader.interrupt();
            }
            if (errors != null) {
                errors.interrupt();
            }
            if (current != null) {
                current.destroy();
                if (current.isAlive()) {
                    current.destroyForcibly();
                }
                closeStreams(current);
            }
            failQueued(new McpException("The MCP transport is closed"));
        }
    }

    /** Terminates the process and threads when close raced with start. */
    private void terminate(Process launched, Thread reader, Thread errors, Thread writer) {
        writer.interrupt();
        reader.interrupt();
        errors.interrupt();
        launched.destroy();
        if (launched.isAlive()) {
            launched.destroyForcibly();
        }
        closeStreams(launched);
        failQueued(new McpException("The MCP transport is closed"));
    }

    /** Writes queued messages to the process's stdin in order. */
    private void writeLoop(Handler receiver, Process launched) {
        BufferedWriter writer = new BufferedWriter(new OutputStreamWriter(launched.getOutputStream(), UTF_8));
        try {
            while (!closed.get()) {
                Outgoing item = outgoing.take();
                try {
                    writer.write(item.message);
                    writer.newLine();
                    writer.flush();
                    item.future.complete(null);
                } catch (IOException writeFailure) {
                    item.future.completeExceptionally(
                            new McpException("Sending an MCP message to the server process failed", writeFailure));
                    if (!closed.get()) {
                        receiver.onFailure(new McpException("Writing to the MCP server process failed", writeFailure));
                    }
                    return;
                }
            }
        } catch (InterruptedException interrupt) {
            Thread.currentThread().interrupt();
        } finally {
            try {
                writer.close();
            } catch (IOException ignored) {
                // The process is going away; nothing is left to flush.
            }
            failQueued(new McpException(closed.get() ? "The MCP transport is closed" : "The MCP writer stopped"));
        }
    }

    /** Fails all queued sends that no writer will take. */
    private void failQueued(McpException failure) {
        Outgoing item;
        while ((item = outgoing.poll()) != null) {
            item.future.completeExceptionally(failure);
        }
    }

    /** Reads bounded lines from the process's stdout until end of stream or failure. */
    private void read(Handler receiver, Process launched) {
        try (InputStream input = new BufferedInputStream(launched.getInputStream())) {
            while (true) {
                String line;
                try {
                    line = readLine(input, maxMessageBytes);
                } catch (McpException tooLarge) {
                    if (!closed.get()) {
                        receiver.onFailure(tooLarge);
                    }
                    return;
                }
                if (line == null) {
                    if (!closed.get()) {
                        receiver.onFailure(new McpException("The MCP server process closed its output"));
                    }
                    return;
                }
                if (line.isBlank()) {
                    continue;
                }
                try {
                    receiver.onMessage(line);
                } catch (RuntimeException failure) {
                    log.log(Level.WARNING, "An MCP message handler failed", failure);
                }
            }
        } catch (IOException failure) {
            if (!closed.get()) {
                receiver.onFailure(new McpException("Reading the MCP server process output failed", failure));
            }
        }
    }

    /** Reads one newline-terminated line, refusing more than {@code maxBytes} bytes. */
    private static @Nullable String readLine(InputStream input, int maxBytes) throws IOException {
        ByteArrayOutputStream line = new ByteArrayOutputStream();
        int value;
        boolean any = false;
        while ((value = input.read()) != -1) {
            any = true;
            if (value == '\n') {
                break;
            }
            if (line.size() + 1 > maxBytes) {
                throw new McpException("MCP stdio message exceeds " + maxBytes + " bytes");
            }
            line.write(value);
        }
        if (!any) {
            return null;
        }
        byte[] bytes = line.toByteArray();
        int length = bytes.length;
        if (length > 0 && bytes[length - 1] == '\r') {
            length--;
        }
        return new String(bytes, 0, length, UTF_8);
    }

    /** Drains the process's stderr to the logger so the pipe cannot fill. */
    private void drainErrors(Process launched) {
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(launched.getErrorStream(), UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                log.fine(line);
            }
        } catch (IOException failure) {
            if (!closed.get()) {
                log.log(Level.FINE, "Reading the MCP server process stderr failed", failure);
            }
        }
    }

    /** Closes the process's standard streams so blocked reads and writes end. */
    private static void closeStreams(Process launched) {
        closeQuietly(launched.getInputStream());
        closeQuietly(launched.getErrorStream());
        closeQuietly(launched.getOutputStream());
    }

    private static void closeQuietly(InputStream stream) {
        try {
            stream.close();
        } catch (IOException ignored) {
            // The process is being released; a stream already gone is the expected case.
        }
    }

    private static void closeQuietly(java.io.OutputStream stream) {
        try {
            stream.close();
        } catch (IOException ignored) {
            // The process is being released; a stream already gone is the expected case.
        }
    }

    /** One queued line and its send future. */
    private static class Outgoing {

        private final String message;

        private final CompletableFuture<Void> future = new CompletableFuture<>();

        private Outgoing(String message) {
            this.message = message;
        }

    }

}
