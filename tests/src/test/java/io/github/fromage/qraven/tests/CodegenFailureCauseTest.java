package io.github.fromage.qraven.tests;

import io.github.fromage.qraven.hardcoded.runtime.QuarkusBuildHelper;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** A failing code generation must surface its real cause, not a message-less InvocationTargetException. */
public class CodegenFailureCauseTest {

    public static void failsChecked(String a, int b) throws IOException {
        throw new IOException("codegen exploded " + a + b);
    }

    public static void failsError() {
        throw new StackOverflowError("deep codegen");
    }

    public static void succeeds(String[] sink) {
        sink[0] = "ran";
    }

    private static Method m(String name, Class<?>... types) throws Exception {
        return CodegenFailureCauseTest.class.getMethod(name, types);
    }

    @Test
    void realCauseIsSurfacedWithItsMessage() throws Exception {
        Method method = m("failsChecked", String.class, int.class);
        assertThatThrownBy(() -> QuarkusBuildHelper.invokeCodegen(method, "x", 1))
                .isExactlyInstanceOf(IOException.class)
                .hasMessage("codegen exploded x1")
                .satisfies(t -> assertThat(t.getSuppressed()).hasSize(1)
                        .allSatisfy(s -> assertThat(s).isInstanceOf(InvocationTargetException.class)));
    }

    @Test
    void errorsAreRethrownAsErrors() throws Exception {
        Method method = m("failsError");
        assertThatThrownBy(() -> QuarkusBuildHelper.invokeCodegen(method))
                .isExactlyInstanceOf(StackOverflowError.class)
                .hasMessage("deep codegen");
    }

    @Test
    void successPassesArguments() throws Exception {
        String[] sink = new String[1];
        QuarkusBuildHelper.invokeCodegen(m("succeeds", String[].class), (Object) sink);
        assertThat(sink[0]).isEqualTo("ran");
    }
}
