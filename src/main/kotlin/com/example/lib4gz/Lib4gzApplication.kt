package com.example.lib4gz

import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.context.properties.ConfigurationPropertiesScan
import org.springframework.boot.runApplication
import org.springframework.context.annotation.Configuration
import org.springframework.scheduling.annotation.EnableScheduling

@SpringBootApplication
@ConfigurationPropertiesScan   // binds every @ConfigurationProperties class, e.g. MailProperties, RaceProperties
class Lib4gzApplication

/** `@Scheduled` methods, the clean-up jobs, run on the main server only, never on the live-only one. */
@Configuration
@EnableScheduling
@ConditionalOnProperty("application.fisher.live.enabled", havingValue = "false", matchIfMissing = true)
class SchedulingConfig

fun main(args: Array<String>) {
	runApplication<Lib4gzApplication>(*args)
}
