package com.onlinejudge.worker.sandbox;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.exception.DockerException;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.AccessMode;
import com.github.dockerjava.api.model.Bind;
import com.github.dockerjava.api.model.Capability;
import com.github.dockerjava.api.model.Frame;
import com.github.dockerjava.api.model.HostConfig;
import com.github.dockerjava.api.model.Volume;
import com.onlinejudge.worker.config.LanguageRegistry.LanguageSpec;
import com.onlinejudge.worker.config.SandboxProperties;
import com.onlinejudge.worker.service.InfraException;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

@Component
public class SandboxRunner {

    private static final Logger log = LoggerFactory.getLogger(SandboxRunner.class);
    private static final Pattern USER_TIME = Pattern.compile("User time \\(seconds\\): ([\\d.]+)");
    private static final Pattern SYS_TIME = Pattern.compile("System time \\(seconds\\): ([\\d.]+)");
    private static final Pattern MAX_RSS = Pattern.compile("Maximum resident set size \\(kbytes\\): (\\d+)");
    private static final int SIGXFSZ_EXIT = 128 + 25;

    private final DockerClient docker;
    private final SandboxProperties props;
    private final String seccomp;

    public SandboxRunner(DockerClient docker, SandboxProperties props, String seccompProfile) {
        this.docker = docker;
        this.props = props;
        this.seccomp = seccompProfile;
    }

    public record CompileResult(long exitCode, boolean timedOut, String logTail, Map<String, byte[]> artifacts) {
    }

    public record RunResult(long exitCode, boolean oomKilled, boolean timedOut, byte[] output,
                            String stderrTail, long cpuTimeMs, long peakRssKb, long wallMs) {
    }

    public CompileResult compile(String jobId, LanguageSpec spec, byte[] source) {
        String volume = createWorkVolume(jobId, "compile");
        String id = create("judge-" + jobId + "-compile", spec.image(), spec.compileCmd(),
                props.compileMemoryKb() * 1024L, volume);
        try {
            copyIn(id, Map.of(spec.sourceFile(), source));
            docker.startContainerCmd(id).exec();
            boolean timedOut = !awaitExit(id, props.compileTimeoutS() * 1000L);
            if (timedOut) {
                kill(id);
            }
            long exit = exitCode(id);
            String logs = logTail(id, 8192);
            Map<String, byte[]> artifacts = timedOut || exit != 0
                    ? Map.of()
                    : copyOutMatching(id, "/work", spec.artifacts());
            return new CompileResult(exit, timedOut, logs, artifacts);
        } finally {
            remove(id);
            removeVolume(volume);
        }
    }

    public RunResult run(String jobId, int ordinal, LanguageSpec spec, Map<String, byte[]> artifacts,
                         byte[] input, long memoryKb, long wallLimitMs) {
        String inner = spec.runCmd() + " < /work/.in > /work/.out 2> /work/.err";
        // bash ulimit -f is in 1024-byte blocks; SIGXFSZ (signal 25, exit 153) on output flood
        String script = "ulimit -f " + (props.outputCapBytes() / 1024)
                + "; exec /usr/bin/time -v -o /work/.time bash -c " + shellQuote(inner);
        String volume = createWorkVolume(jobId, "run-" + ordinal);
        String id = create("judge-" + jobId + "-run-" + ordinal, spec.image(), script, memoryKb * 1024L, volume);
        try {
            Map<String, byte[]> files = new HashMap<>(artifacts);
            files.put(".in", input);
            copyIn(id, files);
            long start = System.nanoTime();
            docker.startContainerCmd(id).exec();
            boolean timedOut = !awaitExit(id, wallLimitMs);
            if (timedOut) {
                kill(id);
            }
            long wallMs = (System.nanoTime() - start) / 1_000_000;
            boolean oom = oomKilled(id);
            long exit = exitCode(id);
            byte[] output = copyOutFile(id, "/work/.out", props.outputCapBytes() + 1);
            String stderr = new String(copyOutFile(id, "/work/.err", 8192), StandardCharsets.UTF_8);
            String time = new String(copyOutFile(id, "/work/.time", 8192), StandardCharsets.UTF_8);
            return new RunResult(exit, oom, timedOut, output, stderr,
                    cpuTimeMs(time), peakRssKb(time), wallMs);
        } finally {
            remove(id);
            removeVolume(volume);
        }
    }

    public static boolean isOutputFlood(RunResult result, long outputCapBytes) {
        return result.exitCode() == SIGXFSZ_EXIT || result.output().length >= outputCapBytes;
    }

    // /work is a per-job named volume, not tmpfs: docker cp cannot address tmpfs mounts
    // under a read-only rootfs (probe-verified). Volume is removed after every job;
    // ulimit -f + the wall watchdog bound what untrusted code can write to it.
    private String createWorkVolume(String jobId, String phase) {
        String name = "judge-work-" + jobId + "-" + phase;
        docker.createVolumeCmd().withName(name).withLabels(Map.of("judge.job", jobId)).exec();
        return name;
    }

    private void removeVolume(String name) {
        try {
            docker.removeVolumeCmd(name).exec();
        } catch (DockerException e) {
            log.warn("volume cleanup failed for {}", name, e);
        }
    }

    private String create(String name, String image, String script, long memoryBytes, String workVolume) {
        HostConfig hostConfig = HostConfig.newHostConfig()
                .withNetworkMode("none")
                .withReadonlyRootfs(true)
                .withBinds(new Bind(workVolume, new Volume("/work"), AccessMode.rw))
                .withTmpFs(Map.of(
                        "/tmp", "rw,noexec,nosuid,size=" + props.tmpTmpfsMb() + "m,mode=1777"))
                .withMemory(memoryBytes)
                .withMemorySwap(memoryBytes)
                .withCpuPeriod(100_000L)
                .withCpuQuota((long) (props.runCpus() * 100_000))
                .withPidsLimit(props.pidsLimit())
                .withCapDrop(Capability.ALL)
                .withSecurityOpts(List.of("no-new-privileges", "seccomp=" + seccomp))
                .withAutoRemove(false);
        return docker.createContainerCmd(image)
                .withName(name)
                .withHostConfig(hostConfig)
                .withCmd("bash", "-c", script)
                .withWorkingDir("/work")
                .withUser("10001:10001")
                .withEnv("HOME=/work")
                .withAttachStdout(true)
                .withAttachStderr(true)
                .withTty(false)
                .exec()
                .getId();
    }

    private boolean awaitExit(String id, long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (!Boolean.TRUE.equals(docker.inspectContainerCmd(id).exec().getState().getRunning())) {
                return true;
            }
            try {
                Thread.sleep(40);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return false;
    }

    private void kill(String id) {
        try {
            docker.killContainerCmd(id).exec();
        } catch (DockerException e) {
            log.debug("kill raced with exit for {}: {}", id, e.getMessage());
        }
        // kill is async: force-remove right after it fails with "did not receive an
        // exit event" and leaks the container + work volume. Wait for the exit to land.
        awaitExit(id, 5000);
    }

    private void remove(String id) {
        for (int attempt = 1; ; attempt++) {
            try {
                docker.removeContainerCmd(id).withForce(true).withRemoveVolumes(true).exec();
                return;
            } catch (NotFoundException e) {
                return;
            } catch (DockerException e) {
                if (attempt >= 5) {
                    log.warn("container cleanup failed for {}", id, e);
                    return;
                }
                try {
                    Thread.sleep(200);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    private long exitCode(String id) {
        Long exit = docker.inspectContainerCmd(id).exec().getState().getExitCodeLong();
        return exit == null ? -1 : exit;
    }

    private boolean oomKilled(String id) {
        return Boolean.TRUE.equals(docker.inspectContainerCmd(id).exec().getState().getOOMKilled());
    }

    private String logTail(String id, int cap) {
        StringBuilder buffer = new StringBuilder();
        try {
            docker.logContainerCmd(id).withStdOut(true).withStdErr(true).withTail(200)
                    .exec(new ResultCallback.Adapter<Frame>() {
                        @Override
                        public void onNext(Frame frame) {
                            if (buffer.length() < cap) {
                                buffer.append(new String(frame.getPayload(), StandardCharsets.UTF_8));
                            }
                        }
                    }).awaitCompletion();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (DockerException e) {
            log.debug("log fetch failed for {}", id, e);
        }
        return buffer.substring(0, Math.min(buffer.length(), cap));
    }

    private void copyIn(String id, Map<String, byte[]> files) {
        try {
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            try (TarArchiveOutputStream tar = new TarArchiveOutputStream(buffer)) {
                tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX);
                for (Map.Entry<String, byte[]> file : files.entrySet()) {
                    TarArchiveEntry entry = new TarArchiveEntry(file.getKey());
                    entry.setSize(file.getValue().length);
                    // 0755: compiled artifacts must stay executable after copy-in;
                    // source/input files being world-readable is harmless in a single-tenant sandbox
                    entry.setMode(0755);
                    tar.putArchiveEntry(entry);
                    tar.write(file.getValue());
                    tar.closeArchiveEntry();
                }
            }
            docker.copyArchiveToContainerCmd(id)
                    .withRemotePath("/work")
                    .withTarInputStream(new ByteArrayInputStream(buffer.toByteArray()))
                    .exec();
        } catch (Exception e) {
            throw new InfraException("copy-in failed for " + id, e);
        }
    }

    private byte[] copyOutFile(String id, String path, long cap) {
        // container teardown can lag Running=false when many processes die at once
        // (fork bomb); retry briefly before giving up
        RuntimeException last = null;
        for (int attempt = 0; attempt < 4; attempt++) {
            try (InputStream stream = docker.copyArchiveFromContainerCmd(id, path).exec();
                 TarArchiveInputStream tar = new TarArchiveInputStream(stream)) {
                TarArchiveEntry entry;
                while ((entry = tar.getNextEntry()) != null) {
                    if (!entry.isDirectory()) {
                        return readCapped(tar, cap, true);
                    }
                }
                return new byte[0];
            } catch (NotFoundException e) {
                return new byte[0];
            } catch (Exception e) {
                last = new InfraException("copy-out failed for " + path + " in " + id
                        + ": " + e.getClass().getSimpleName() + " " + e.getMessage(), e);
                try {
                    Thread.sleep(250);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw last;
                }
            }
        }
        throw last;
    }

    private Map<String, byte[]> copyOutMatching(String id, String dir, List<String> globs) {
        List<java.nio.file.PathMatcher> matchers = new ArrayList<>();
        for (String glob : globs) {
            matchers.add(java.nio.file.FileSystems.getDefault().getPathMatcher("glob:" + glob));
        }
        Map<String, byte[]> matched = new HashMap<>();
        try (InputStream stream = docker.copyArchiveFromContainerCmd(id, dir).exec();
             TarArchiveInputStream tar = new TarArchiveInputStream(stream)) {
            TarArchiveEntry entry;
            while ((entry = tar.getNextEntry()) != null) {
                if (entry.isDirectory()) {
                    continue;
                }
                String name = entry.getName();
                int slash = name.indexOf('/');
                String relative = slash >= 0 ? name.substring(slash + 1) : name;
                boolean matches = matchers.stream()
                        .anyMatch(m -> m.matches(java.nio.file.Path.of(relative)));
                if (matches) {
                    matched.put(relative, readCapped(tar, props.workTmpfsMb() * 1024L * 1024L, false));
                }
            }
        } catch (Exception e) {
            throw new InfraException("artifact copy-out failed for " + id, e);
        }
        return matched;
    }

    private static byte[] readCapped(InputStream in, long cap, boolean truncate) throws Exception {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        byte[] chunk = new byte[8192];
        int read;
        while ((read = in.read(chunk)) != -1) {
            if (buffer.size() + read > cap) {
                if (!truncate) {
                    throw new InfraException("copy-out exceeded cap " + cap);
                }
                buffer.write(chunk, 0, (int) (cap - buffer.size()));
                break;
            }
            buffer.write(chunk, 0, read);
        }
        return buffer.toByteArray();
    }

    private static long cpuTimeMs(String timeOutput) {
        double user = parseDouble(USER_TIME, timeOutput);
        double sys = parseDouble(SYS_TIME, timeOutput);
        return Math.round((user + sys) * 1000);
    }

    private static long peakRssKb(String timeOutput) {
        Matcher matcher = MAX_RSS.matcher(timeOutput);
        return matcher.find() ? Long.parseLong(matcher.group(1)) : 0;
    }

    private static double parseDouble(Pattern pattern, String text) {
        Matcher matcher = pattern.matcher(text);
        return matcher.find() ? Double.parseDouble(matcher.group(1)) : 0;
    }

    private static String shellQuote(String value) {
        return "'" + value.replace("'", "'\\''") + "'";
    }
}
