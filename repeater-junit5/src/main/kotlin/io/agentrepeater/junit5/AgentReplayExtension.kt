package io.agentrepeater.junit5

import io.agentrepeater.engine.ReplayConfig
import io.agentrepeater.engine.ReplaySession
import io.agentrepeater.protocol.CassetteCodec
import io.agentrepeater.protocol.model.AgentCassette
import org.junit.jupiter.api.extension.ExtensionContext
import org.junit.jupiter.api.extension.ParameterContext
import org.junit.jupiter.api.extension.ParameterResolutionException
import org.junit.jupiter.api.extension.ParameterResolver
import org.junit.platform.commons.support.AnnotationSupport
import java.nio.file.Files
import java.nio.file.Paths

class AgentReplayExtension : ParameterResolver {

    override fun supportsParameter(parameterContext: ParameterContext, extensionContext: ExtensionContext): Boolean {
        val type = parameterContext.parameter.type
        return type == ReplaySession::class.java || type == AgentCassette::class.java
    }

    override fun resolveParameter(parameterContext: ParameterContext, extensionContext: ExtensionContext): Any {
        val method = extensionContext.requiredTestMethod
        val annotation = AnnotationSupport.findAnnotation(method, AgentReplayTest::class.java)
            .orElseThrow {
                ParameterResolutionException("Missing @AgentReplayTest annotation on method ${method.name}")
            }

        val cassette = loadCassette(annotation.cassette, extensionContext.requiredTestClass.classLoader)
        return when (parameterContext.parameter.type) {
            AgentCassette::class.java -> cassette
            ReplaySession::class.java -> ReplaySession(
                cassette = cassette,
                config = ReplayConfig(
                    mode = annotation.mode,
                    allowedLiveLlmHosts = annotation.allowedLiveLlmHosts.toSet(),
                    allowIdempotentReadReuse = annotation.allowIdempotentReadReuse,
                    enforceAllRecordedWritesCompleted = annotation.enforceAllRecordedWritesCompleted
                )
            )

            else -> throw ParameterResolutionException("Unsupported parameter type: ${parameterContext.parameter.type}")
        }
    }

    private fun loadCassette(location: String, classLoader: ClassLoader): AgentCassette {
        val path = Paths.get(location)
        return if (Files.isRegularFile(path)) {
            CassetteCodec.read(path)
        } else {
            CassetteCodec.readResource(location, classLoader)
        }
    }
}
