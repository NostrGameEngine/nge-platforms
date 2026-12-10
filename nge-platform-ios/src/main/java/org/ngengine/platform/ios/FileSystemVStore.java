/**
 * BSD 3-Clause License
 * 
 * Copyright (c) 2025, Riccardo Balbo
 * 
 * Redistribution and use in source and binary forms, with or without
 * modification, are permitted provided that the following conditions are met:
 * 
 * 1. Redistributions of source code must retain the above copyright notice, this
 *    list of conditions and the following disclaimer.
 * 
 * 2. Redistributions in binary form must reproduce the above copyright notice,
 *    this list of conditions and the following disclaimer in the documentation
 *    and/or other materials provided with the distribution.
 * 
 * 3. Neither the name of the copyright holder nor the names of its
 *    contributors may be used to endorse or promote products derived from
 *    this software without specific prior written permission.
 * 
 * THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS"
 * AND ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE
 * IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE ARE
 * DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT HOLDER OR CONTRIBUTORS BE LIABLE
 * FOR ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL
 * DAMAGES (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR
 * SERVICES; LOSS OF USE, DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER
 * CAUSED AND ON ANY THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY,
 * OR TORT (INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE
 * OF THIS SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.
 */
package org.ngengine.platform.ios;

import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import org.ngengine.platform.AsyncExecutor;
import org.ngengine.platform.AsyncTask;
import org.ngengine.platform.NGEPlatform;
import org.ngengine.platform.VStore.VStoreBackend;

public class FileSystemVStore implements VStoreBackend {

    private final AsyncExecutor executor;
    private final Path basePath;

    public FileSystemVStore(Path basePath) {
        this.basePath = basePath;
        NGEPlatform platform = NGEPlatform.get();
        this.executor = platform.newAsyncExecutor(VStoreBackend.class);
    }

    @Override
    public AsyncTask<InputStream> read(String path) {
        return NGEPlatform
            .get()
            .promisify(
                (res, rej) -> {
                    try {
                        Path fullPath = Util.safePath(basePath, path, false);
                        InputStream input = Files.newInputStream(fullPath);
                        try {
                            res.accept(input);
                        } catch (RuntimeException | Error failure) {
                            try {
                                input.close();
                            } catch (IOException cleanup) {
                                failure.addSuppressed(cleanup);
                            }
                            throw failure;
                        }
                    } catch (IOException e) {
                        rej.accept(e);
                    }
                },
                executor
            );
    }

    @Override
    public AsyncTask<OutputStream> write(String path) {
        return NGEPlatform
            .get()
            .promisify(
                (res, rej) -> {
                    try {
                        Path fullPath = Util.safePath(basePath, path, true);
                        SafeFileOutputStream os = SafeFileOutputStream.open(fullPath);
                        try {
                            res.accept(os);
                        } catch (RuntimeException | Error failure) {
                            os.abort(failure);
                            throw failure;
                        }
                    } catch (IOException e) {
                        rej.accept(e);
                    } catch (RuntimeException e) {
                        rej.accept(e);
                    }
                },
                executor
            );
    }

    @Override
    public AsyncTask<Boolean> exists(String path) {
        return NGEPlatform
            .get()
            .promisify(
                (res, rej) -> {
                    try {
                        Path fullPath = Util.safePath(basePath, path, false);
                        res.accept(fullPath != null && Files.exists(fullPath));
                    } catch (IOException e) {
                        res.accept(false);
                    }
                },
                executor
            );
    }

    @Override
    public AsyncTask<Void> delete(String path) {
        return NGEPlatform
            .get()
            .promisify(
                (res, rej) -> {
                    try {
                        Path fullPath = Util.safePath(basePath, path, false);
                        if (fullPath != null) {
                            Files.deleteIfExists(fullPath);
                        }
                        res.accept(null);
                    } catch (IOException e) {
                        rej.accept(e);
                    }
                },
                executor
            );
    }

    @Override
    public AsyncTask<List<String>> listAll() {
        return NGEPlatform
            .get()
            .promisify(
                (res, rej) -> {
                    try (var walk = Files.walk(basePath)) {
                        List<String> files = walk
                            .filter(path -> Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
                            .map(basePath::relativize)
                            .map(Path::toString)
                            .toList();
                        res.accept(files);
                    } catch (IOException e) {
                        rej.accept(e);
                    }
                },
                executor
            );
    }

    /**
     * An OutputStream that writes to a temporary file and atomically moves it
     * to the target location on close, preventing corruption if the process is
     * interrupted or crashes during write.
     */
    private static final class SafeFileOutputStream extends OutputStream {

        private final Path targetPath;
        private final Path tempPath;
        private final FileOutputStream tempStream;
        private boolean closed = false;

        private SafeFileOutputStream(Path targetPath, Path tempPath, FileOutputStream tempStream) {
            this.targetPath = targetPath;
            this.tempPath = tempPath;
            this.tempStream = tempStream;
        }

        static SafeFileOutputStream open(Path targetPath) throws IOException {
            Path parent = java.util.Objects.requireNonNull(targetPath.getParent(), "Store parent directory");
            Path temporary = Files.createTempFile(parent, "vstore", ".tmp");
            try {
                return new SafeFileOutputStream(targetPath, temporary, new FileOutputStream(temporary.toFile()));
            } catch (IOException | RuntimeException | Error failure) {
                try {
                    Files.deleteIfExists(temporary);
                } catch (IOException cleanup) {
                    failure.addSuppressed(cleanup);
                }
                throw failure;
            }
        }

        @Override
        public void write(int b) throws IOException {
            tempStream.write(b);
        }

        @Override
        public void write(byte[] b) throws IOException {
            tempStream.write(b);
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            tempStream.write(b, off, len);
        }

        @Override
        public void flush() throws IOException {
            tempStream.flush();
        }

        void abort(Throwable failure) {
            if (closed) return;
            closed = true;
            try {
                tempStream.close();
            } catch (IOException cleanup) {
                failure.addSuppressed(cleanup);
            }
            try {
                Files.deleteIfExists(tempPath);
            } catch (IOException cleanup) {
                failure.addSuppressed(cleanup);
            }
        }

        @Override
        public void close() throws IOException {
            if (closed) {
                return;
            }

            closed = true;
            try {
                try (FileOutputStream output = tempStream) {
                    output.flush();
                    output.getFD().sync();
                }
                Files.move(tempPath, targetPath, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException | RuntimeException | Error failure) {
                try {
                    Files.deleteIfExists(tempPath);
                } catch (IOException cleanup) {
                    failure.addSuppressed(cleanup);
                }
                throw failure;
            }
        }
    }
}
