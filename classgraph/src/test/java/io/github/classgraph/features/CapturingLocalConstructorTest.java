package io.github.classgraph.features;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.util.List;

import org.junit.jupiter.api.Test;

import io.github.classgraph.ClassGraph;

/** Tests parameter metadata on local class constructors with captured values. */
public class CapturingLocalConstructorTest {
    /** Marks an explicitly declared constructor parameter. */
    @Retention(RetentionPolicy.RUNTIME)
    @Target(ElementType.PARAMETER)
    public @interface SourceParameter {
    }

    /** Captured fields become trailing constructor parameters without source annotations or generic signatures. */
    @Test
    public void capturingLocalConstructorParameterMetadata() {
        final var captured = new StringBuilder();
        class Local {
            Local(@SourceParameter final List<Integer> values) {
                captured.append(values);
            }
        }
        final var localClassName = new Local(List.of()).getClass().getName();
        try (var scanResult = new ClassGraph().enableClasspath().enableClassInfo().enableMethodInfo()
                .enableAnnotationInfo().ignoreClassVisibility().ignoreMethodVisibility()
                .acceptClasses(localClassName).scan()) {
            final var params = scanResult.getClassInfo(localClassName).getDeclaredConstructorInfo().getFirst()
                    .getParameterInfo();
            assertThat(params).hasSize(3);
            assertThat(params.get(0).isMandated()).isTrue();
            assertThat(params.get(0).getDirectAnnotationInfo()).isEmpty();
            assertThat(params.get(1).getDirectAnnotationInfo().getNames())
                    .containsExactly(SourceParameter.class.getName());
            assertThat(params.get(1).getTypeSignature()).hasToString("java.util.List<java.lang.Integer>");
            assertThat(params.get(2).isSynthetic()).isTrue();
            assertThat(params.get(2).getDirectAnnotationInfo()).isEmpty();
            assertThat(params.get(2).getTypeSignature()).isNull();
        }
    }
}
