package io.github.fromage.qraven.tests;

import org.junit.platform.launcher.LauncherSession;
import org.junit.platform.launcher.LauncherSessionListener;

/** Makes the test JVM hermetic before any test class is loaded, see {@link TestEnv}. */
public class TestEnvListener implements LauncherSessionListener {

    @Override
    public void launcherSessionOpened(LauncherSession session) {
        TestEnv.init();
    }
}
