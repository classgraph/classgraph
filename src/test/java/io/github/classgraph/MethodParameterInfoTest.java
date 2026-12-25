package io.github.classgraph;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Tests of {@link MethodParameterInfo}. */
class MethodParameterInfoTest {
    /**
     * Two parameters of one method are not equal, even if only their index tells them apart: without
     * {@code -parameters}, two parameters of the same type have no name and no modifiers. (The build compiles the
     * test sources with {@code -parameters}, so the class is compiled here instead.)
     */
    @Test
    void parametersOfOneMethodDifferByTheirIndex(@TempDir final Path tempDir) throws IOException {
        final Path src = tempDir.resolve("NoParameterNames.java");
        Files.write(src, ("package com.xyz.noparamnames;\n" //
                + "public class NoParameterNames {\n" //
                + "    public void sameTypes(String first, String second) {\n" //
                + "    }\n" //
                + "}\n").getBytes(StandardCharsets.UTF_8));
        final JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        assertThat(compiler).as("the tests must be run on a JDK, not a JRE").isNotNull();
        assertThat(compiler.run(null, null, null, "-d", tempDir.toString(), src.toString())).as("javac exit code")
                .isZero();

        final String className = "com.xyz.noparamnames.NoParameterNames";
        try (ScanResult scanResult = new ClassGraph().enableClassInfo().enableMethodInfo()
                .overrideClasspath(tempDir.toString()).acceptClasses(className).scan()) {
            final MethodParameterInfo[] params = scanResult.getClassInfo(className).getMethodInfo("sameTypes")
                    .get(0).getParameterInfo();
            assertThat(params).hasSize(2);
            assertThat(params[0].getName()).isNull();
            assertThat(params[1].getName()).isNull();

            assertThat(params[0]).isNotEqualTo(params[1]);
            assertThat(params[0].hashCode()).isNotEqualTo(params[1].hashCode());
        }
    }
}
