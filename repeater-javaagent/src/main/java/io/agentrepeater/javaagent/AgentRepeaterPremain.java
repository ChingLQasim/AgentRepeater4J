package io.agentrepeater.javaagent;

import io.agentrepeater.bootstrap.AdviceDispatcher;

import java.io.File;
import java.lang.instrument.Instrumentation;
import java.util.jar.JarFile;

/**
 * JVM {@code -javaagent} entry point preparing dual-ClassLoader isolation.
 *
 * <p>Appends {@code repeater-bootstrap} to the {@code BootstrapClassLoader} search path when specified
 * via {@code bootstrapJar=/path/to/repeater-bootstrap.jar}, while keeping instrumentation and serialization
 * dependencies isolated from the host Spring Boot / LangChain4j application.
 */
public final class AgentRepeaterPremain {

    private AgentRepeaterPremain() {
    }

    public static void premain(String agentArgs, Instrumentation inst) {
        initialize(agentArgs, inst);
    }

    public static void agentmain(String agentArgs, Instrumentation inst) {
        initialize(agentArgs, inst);
    }

    private static void initialize(String agentArgs, Instrumentation inst) {
        String bootstrapJarPath = extractOption(agentArgs, "bootstrapJar");
        if (bootstrapJarPath != null && !bootstrapJarPath.isBlank()) {
            File jar = new File(bootstrapJarPath);
            if (jar.isFile()) {
                try {
                    inst.appendToBootstrapClassLoaderSearch(new JarFile(jar));
                } catch (Exception e) {
                    throw new IllegalStateException("Failed to append repeater-bootstrap jar to BootstrapClassLoader: " + jar, e);
                }
            }
        }
        // Phase 2 ByteBuddy SPI transformers (Spring AI / LangChain4j / Koog / JDBC Fence) wire into AdviceDispatcher here.
        AdviceDispatcher.current();
    }

    static String extractOption(String agentArgs, String key) {
        if (agentArgs == null || agentArgs.isBlank()) {
            return null;
        }
        for (String pair : agentArgs.split(",")) {
            int eq = pair.indexOf('=');
            if (eq > 0 && pair.substring(0, eq).trim().equals(key)) {
                return pair.substring(eq + 1).trim();
            }
        }
        return null;
    }
}
