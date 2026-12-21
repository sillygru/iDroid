// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import java.io.File;
import java.io.IOException;
import java.util.List;

/**
 * The shaders gpu-host keeps for compiling ahead of their first use (reims-vgpu's
 * graphics/precompile.rs), in a directory the GPU cache wipe leaves alone.
 */
final class ShaderPrecompile {
    static final String ENV = "REIMS_VGPU_PRECOMPILE";

    /**
     * Asks gpu-host to count the guest's compiles into `compiling` (its `watch` file), or to stop:
     * while the note is on and shown, and not otherwise, as the count costs it a lock each turn.
     * The host takes a `watch` not touched for 5 s as left by an app process that ended, so the
     * note touches it again at each poll.
     */
    static void watch(File dir, boolean on) {
        File file = new File(dir, "watch");
        try {
            if (on) {
                dir.mkdirs();
                if (!file.createNewFile()) file.setLastModified(System.currentTimeMillis());
            } else {
                file.delete();
            }
        } catch (IOException ignored) {
            // The note then shows the precompile's progress alone.
        }
    }

    /** A `compiling` the host has not written again for this long is left from one that ended. */
    static final long COMPILING_STALE_MS = 5_000;
    /** A `progress` of a running replay not written again for this long is left from one that ended. */
    static final long PROGRESS_STALE_MS = 60_000;

    private ShaderPrecompile() {}

    /**
     * How many of the guest's compiles gpu-host has queued or running, as its `compiling` file
     * in `dir` says at `now` (wall-clock milliseconds): 0 where there is none or it is stale.
     */
    static int compiling(File dir, long now) {
        File file = new File(dir, "compiling");
        String line = fresh(file, now, COMPILING_STALE_MS);
        if (line == null) return 0;
        try {
            return Math.max(0, Integer.parseInt(line));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /**
     * How far a running replay of the kept shaders got, {done, total}, as the host's `progress`
     * file in `dir` says at `now`; null where none runs ("idle", "done", "stopped" or stale).
     */
    static int[] progress(File dir, long now) {
        String line = fresh(new File(dir, "progress"), now, PROGRESS_STALE_MS);
        if (line == null) return null;
        String[] parts = line.split("\\s+");
        if (parts.length < 3 || !parts[0].equals("running")) return null;
        try {
            int done = Integer.parseInt(parts[1]), total = Integer.parseInt(parts[2]);
            return total > 0 && done >= 0 ? new int[] {Math.min(done, total), total} : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** The first line of `file`, trimmed, where it was written within `staleMs` of `now`. */
    private static String fresh(File file, long now, long staleMs) {
        long at = file.lastModified();
        if (at == 0 || now - at > staleMs) return null;
        List<String> lines = Kernel.lines(file);
        return lines.isEmpty() ? null : lines.get(0).trim();
    }

    static File dir(File gpuDir) {
        return new File(gpuDir, "precompile");
    }

    /** Asks gpu-host to compile every kept shader again, at its next start or now if it runs. */
    static void start(File dir) {
        dir.mkdirs();
        try {
            new File(dir, "force").createNewFile();
        } catch (IOException ignored) {
            // The shaders then compile at their first use, as without this.
        }
    }
}
