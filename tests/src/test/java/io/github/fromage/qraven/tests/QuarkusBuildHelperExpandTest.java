package io.github.fromage.qraven.tests;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import io.github.fromage.qraven.hardcoded.runtime.QuarkusBuildHelper;

class QuarkusBuildHelperExpandTest {

    @Test
    void normalExpansionUnchanged() {
        System.setProperty("qraven.t53.a", "A");
        System.setProperty("qraven.t53.b", "<${qraven.t53.a}>");
        try {
            assertThat(QuarkusBuildHelper.expandProperties("plain")).isEqualTo("plain");
            assertThat(QuarkusBuildHelper.expandProperties("x-${qraven.t53.a}-y")).isEqualTo("x-A-y");
            // resolved values are still re-expanded
            assertThat(QuarkusBuildHelper.expandProperties("${qraven.t53.b}")).isEqualTo("<A>");
            assertThat(QuarkusBuildHelper.expandProperties("${qraven.t53.missing}")).isEmpty();
            assertThat(QuarkusBuildHelper.expandProperties("a${unclosed")).isEqualTo("a${unclosed");
        } finally {
            System.clearProperty("qraven.t53.a");
            System.clearProperty("qraven.t53.b");
        }
    }

    @Test
    @Timeout(10)
    void selfReferencingPropertyFailsWithName() {
        System.setProperty("qraven.t53.self", "x${qraven.t53.self}");
        try {
            assertThatThrownBy(() -> QuarkusBuildHelper.expandProperties("${qraven.t53.self}"))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("qraven.t53.self");
        } finally {
            System.clearProperty("qraven.t53.self");
        }
    }
}
