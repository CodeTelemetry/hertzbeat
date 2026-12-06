/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.apache.hertzbeat.manager.script;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.File;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.yaml.snakeyaml.Yaml;

/**
 * Test-only verification overlay for PR #4421 (issue #3533), not part of the PR.
 *
 * <p>Runs the CPU idle part of each Linux-family and FreeBSD template (everything after the
 * context-switch command) against deterministic counter samples. Linux reads of
 * {@code /proc/stat} are redirected to fixture files by text substitution in the test; FreeBSD
 * {@code sysctl} and the legacy {@code vmstat} are mocked on {@code PATH}. The same assertions
 * run on the pre-fix baseline, where the idle value comes from the mocked integer vmstat.
 */
@EnabledOnOs(OS.LINUX)
class CpuIdleSampleFixtureTest {

    private static final String MARKER = "vmstat 1 1 | awk 'NR==3{print $12}';";

    private static final List<String> LINUX_TEMPLATES = List.of(
            "app-almalinux.yml", "app-centos.yml", "app-coreos.yml", "app-debian.yml",
            "app-euleros.yml", "app-linux.yml", "app-linux_script.yml", "app-opensuse.yml",
            "app-redhat.yml", "app-rockylinux.yml", "app-ubuntu.yml");

    /** Fields: name, linux sample 1, linux sample 2, freebsd sample 1, freebsd sample 2, expected idle. */
    static Stream<Arguments> cases() {
        String[][] scenarios = {
            // linux: user..steal deltas 48+1+10+49+2+0+1+0 = 111, idle delta 49 -> 44.14; guest (7 -> 9) excluded
            // freebsd: user nice sys intr idle deltas 48+1+10+1+49 = 109, idle delta 49 -> 44.95
            {"fractional", "cpu  100 5 20 400 10 1 2 3 7 0", "cpu  148 6 30 449 12 1 3 3 9 0",
                "100 5 20 1 400", "148 6 30 2 449", "44.14", "44.95"},
            // identical samples: zero total delta must not divide by zero
            {"unchanged", "cpu  100 5 20 400 10 1 2 3 7 0", "cpu  100 5 20 400 10 1 2 3 7 0",
                "100 5 20 1 400", "100 5 20 1 400", "0", "0"},
            // counters going backwards (reset): negative total delta
            {"regressed", "cpu  148 6 30 449 12 1 3 3 9 0", "cpu  100 5 20 400 10 1 2 3 7 0",
                "148 6 30 2 449", "100 5 20 1 400", "0", "0"},
        };
        // optional csh-family login shell for the FreeBSD template, e.g. -Dpilot.tcsh=/path/to/tcsh
        String tcsh = System.getProperty("pilot.tcsh", "");
        List<Arguments> arguments = new ArrayList<>();
        for (String[] s : scenarios) {
            for (String template : LINUX_TEMPLATES) {
                arguments.add(Arguments.of(template, "/bin/bash", s[0], s[1], s[2], s[5]));
            }
            arguments.add(Arguments.of("app-freebsd.yml", "/bin/sh", s[0], s[3], s[4], s[6]));
            if (!tcsh.isEmpty()) {
                arguments.add(Arguments.of("app-freebsd.yml", tcsh, s[0], s[3], s[4], s[6]));
            }
        }
        return arguments.stream();
    }

    @ParameterizedTest(name = "{0} {1} {2}")
    @MethodSource("cases")
    void cpuIdleSuffixUsesCounterSamples(String template, String shell, String scenario, String sample1,
                                         String sample2, String expected) throws Exception {
        assumeTrue(Files.isExecutable(Path.of(shell)), "shell not available: " + shell);
        Path workDir = Files.createTempDirectory("cpu-idle-fixture-");
        try {
            String suffix = cpuIdleSuffix(template);
            Path stat1 = workDir.resolve("stat1");
            Path stat2 = workDir.resolve("stat2");
            Files.writeString(stat1, sample1 + "\ncpu0 1 1 1 1 1 1 1 1 0 0\nintr 5\n", StandardCharsets.UTF_8);
            Files.writeString(stat2, sample2 + "\ncpu0 9 9 9 9 9 9 9 9 0 0\nintr 9\n", StandardCharsets.UTF_8);
            suffix = suffix.replaceFirst("/proc/stat", stat1.toString()).replaceFirst("/proc/stat", stat2.toString());
            installMock(workDir, "sysctl", "#!/bin/sh\n"
                    + "c=\"${0}.count\"\n"
                    + "if [ \"$1\" = \"-n\" ] && [ \"$2\" = \"kern.cp_time\" ]; then\n"
                    + "  if [ ! -f \"$c\" ]; then echo '" + sample1 + "'; echo 1 > \"$c\"; else echo '" + sample2 + "'; fi\n"
                    + "  exit 0\n"
                    + "fi\n"
                    + "exit 1\n");
            // legacy vmstat 1 2: whole-percent idle in column 15 of line 4 (used only by the pre-fix templates)
            installMock(workDir, "vmstat", "#!/bin/sh\n"
                    + "echo 'procs -----------memory---------- ---swap-- -----io---- -system-- ------cpu-----'\n"
                    + "echo ' r  b   swpd   free   buff  cache   si   so    bi    bo   in   cs us sy id wa st'\n"
                    + "echo ' 1  0      0 100000  10000 100000    0    0     1     1   10   20  5  2 90  3  0'\n"
                    + "echo ' 0  0      0 100000  10000 100000    0    0     0     0   12   25 30 14 51  5  0'\n");
            ProcessBuilder processBuilder = new ProcessBuilder(shell, "-c", suffix);
            processBuilder.directory(workDir.toFile());
            processBuilder.redirectErrorStream(true);
            String path = System.getenv("PATH");
            processBuilder.environment().put("PATH", workDir + File.pathSeparator + (path == null ? "" : path));
            Process process = processBuilder.start();
            assertTrue(process.waitFor(15, TimeUnit.SECONDS), "timed out: " + template);
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
            assertEquals(0, process.exitValue(), template + " failed with output: " + output);
            assertEquals(expected, output, template + " " + scenario);
        } finally {
            try (Stream<Path> paths = Files.walk(workDir)) {
                paths.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static String cpuIdleSuffix(String template) throws Exception {
        Map<String, Object> app;
        try (InputStream inputStream = CpuIdleSampleFixtureTest.class.getClassLoader()
                .getResourceAsStream("define/" + template)) {
            assertTrue(inputStream != null, template + " not found");
            app = new Yaml().load(inputStream);
        }
        List<Map<String, Object>> metrics = (List<Map<String, Object>>) app.get("metrics");
        Map<String, Object> cpu = metrics.stream().filter(m -> "cpu".equals(m.get("name"))).findFirst()
                .orElseThrow();
        String script;
        if (cpu.get("ssh") != null) {
            script = (String) ((Map<String, Object>) cpu.get("ssh")).get("script");
        } else {
            script = (String) ((Map<String, Object>) cpu.get("script")).get("scriptCommand");
        }
        int marker = script.indexOf(MARKER);
        assertTrue(marker >= 0, template + " cpu script missing context-switch marker");
        return script.substring(marker + MARKER.length()).trim();
    }

    private static void installMock(Path workDir, String name, String body) throws Exception {
        Path file = workDir.resolve(name);
        Files.writeString(file, body, StandardCharsets.UTF_8);
        assertTrue(file.toFile().setExecutable(true));
    }
}
