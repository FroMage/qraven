package io.github.fromage.qraven.hardcoded.runtime;

import java.io.IOException;
import java.io.InputStream;
import java.lang.module.ModuleDescriptor;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

/**
 * What {@code io.github.dmlloyd.maven:module-services-plugin:generate} does: for every {@code provides X with A, B;}
 * of the compiled {@code module-info.class} it writes the {@code META-INF/services/X} file listing the
 * implementations (by binary name, so nested classes use {@code $}), so that the module also works on the class
 * path. An existing service file is overwritten, and a service without implementation gets none.
 */
public final class ModuleServices {

    private ModuleServices() {
    }

    /**
     * @param classesDirectory where {@code module-info.class} is found
     * @param outputDirectory where {@code META-INF/services} is written
     * @param excludeServices the services to leave out
     * @return the number of service files written; 0 when there is no module descriptor
     */
    public static int generate(Path classesDirectory, Path outputDirectory, Set<String> excludeServices)
            throws IOException {
        Path moduleInfo = classesDirectory.resolve("module-info.class");
        if (!Files.isRegularFile(moduleInfo)) {
            return 0;
        }
        ModuleDescriptor descriptor;
        try (InputStream in = Files.newInputStream(moduleInfo)) {
            descriptor = ModuleDescriptor.read(in);
        }
        Path services = outputDirectory.resolve("META-INF/services");
        int count = 0;
        for (ModuleDescriptor.Provides provides : descriptor.provides()) {
            String service = provides.service();
            if (excludeServices.contains(service)) continue;
            List<String> providers = provides.providers();
            if (providers.isEmpty()) continue;
            Files.createDirectories(services);
            StringBuilder content = new StringBuilder(
                    "# NOTE: this file was generated from `module-info.class` by module-services-plugin\n");
            for (String provider : providers) {
                content.append(provider).append('\n');
            }
            Files.writeString(services.resolve(service), content.toString(), StandardCharsets.UTF_8);
            count++;
        }
        return count;
    }
}
