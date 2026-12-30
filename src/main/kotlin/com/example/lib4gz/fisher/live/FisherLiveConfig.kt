package com.example.lib4gz.fisher.live

import com.example.lib4gz.auth.repo.UserRepo
import com.example.lib4gz.common.config.security.JwtProvider
import com.example.lib4gz.common.config.security.loader.AppSecurityConfigLoader
import com.example.lib4gz.courses.service.EnrollmentService
import com.example.lib4gz.fisher.repo.FisherGameRepo
import com.example.lib4gz.fisher.service.FisherGameStore
import com.example.lib4gz.fisher.service.FisherProperties
import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletRequestWrapper
import jakarta.servlet.http.HttpServletResponse
import org.apache.tomcat.websocket.WsWebSocketContainer
import org.springframework.beans.factory.ObjectProvider
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.web.servlet.FilterRegistrationBean
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.Ordered
import org.springframework.web.filter.OncePerRequestFilter
import org.springframework.web.socket.config.annotation.EnableWebSocket
import org.springframework.web.socket.config.annotation.WebSocketConfigurer
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry
import org.springframework.web.socket.server.standard.ServletServerContainerFactoryBean
import java.util.Collections
import java.util.Enumeration

/**
 * The live-only server: everything here exists only with `application.fisher.live.enabled` true. The
 * main server has no live endpoint at all.
 */
@Configuration
@EnableWebSocket
@ConditionalOnProperty("application.fisher.live.enabled", havingValue = "true")
class FisherLiveConfig(
    private val properties: FisherProperties,
    private val jwtProvider: JwtProvider,
    private val enrollmentService: EnrollmentService,
    private val securityConfigLoader: AppSecurityConfigLoader,
    private val handlers: ObjectProvider<FisherLiveHandler>
) : WebSocketConfigurer {

    @Bean
    fun fisherLiveClock() = LiveClock()

    @Bean
    fun fisherLiveBackend(store: FisherGameStore, fisherGameRepo: FisherGameRepo, userRepo: UserRepo): LiveBackend =
        StoreBackend(store, fisherGameRepo, userRepo)

    @Bean
    fun fisherLiveRooms(backend: LiveBackend, clock: LiveClock) = LiveRooms(properties.rules, backend, clock)

    @Bean
    fun fisherLiveHandler(rooms: FisherLiveRooms, userRepo: UserRepo) =
        FisherLiveHandler(properties, jwtProvider, enrollmentService, rooms) { userRepo.findBlockedAmong(it) }

    override fun registerWebSocketHandlers(registry: WebSocketHandlerRegistry) {
        val handler = handlers.getObject()
        registry.addHandler(handler, LIVE_PATTERN)
            .addInterceptors(handler)
            // The origins of security.json's cors list, the one place they are written.
            .setAllowedOriginPatterns(*securityConfigLoader.loadConfig().cors.allowedOriginPatterns.toTypedArray())
    }

    /**
     * The container's own buffers: a message arrives in parts of at most this size, so the handler's
     * size check closes with 4008 before the container's limit could close with 1009.
     */
    @Bean
    fun fisherLiveContainer() = object : ServletServerContainerFactoryBean() {
        override fun afterPropertiesSet() {
            super.afterPropertiesSet()
            // Tomcat checks each session's close timeout on this period, 10 s unless set: once a second,
            // so the 1 s close timeout the handler sets really drops a client that ignores our close frame.
            (getObject() as? WsWebSocketContainer)?.processPeriod = 1
        }
    }.apply {
        setMaxTextMessageBufferSize(properties.maxMessageBytes)
        setMaxBinaryMessageBufferSize(BINARY_BUFFER)
    }

    /**
     * Every address but the live one answers 404, the API document included, before security runs. The live one
     * reaches the handshake with no WebSocket extension offered ([WithoutExtensions]).
     */
    @Bean
    fun fisherLiveOnly(): FilterRegistrationBean<LiveOnlyFilter> =
        FilterRegistrationBean(LiveOnlyFilter()).apply { order = Ordered.HIGHEST_PRECEDENCE }

    class LiveOnlyFilter : OncePerRequestFilter() {
        override fun doFilterInternal(request: HttpServletRequest, response: HttpServletResponse, chain: FilterChain) {
            if (FisherLiveHandler.LIVE_PATH.matches(request.servletPath)) {
                chain.doFilter(WithoutExtensions(request), response)
            } else {
                response.status = HttpServletResponse.SC_NOT_FOUND
            }
        }
    }

    /**
     * The request without its `Sec-WebSocket-Extensions` header, so the handshake agrees to no extension. Every
     * browser offers permessage-deflate, and Tomcat would give each connection a zlib deflater and inflater (about
     * 300 KB of native memory the JVM does not count) and two more 8 KB buffers, and compress every frame on the
     * sender threads: at 930 connections more memory and CPU than the container has (the plan's step 17 load
     * test). Tomcat negotiates from this header itself and has no switch to turn the extension off.
     */
    class WithoutExtensions(request: HttpServletRequest) : HttpServletRequestWrapper(request) {
        override fun getHeader(name: String): String? = if (isExtensions(name)) null else super.getHeader(name)

        override fun getHeaders(name: String): Enumeration<String> =
            if (isExtensions(name)) Collections.emptyEnumeration() else super.getHeaders(name)

        override fun getHeaderNames(): Enumeration<String> =
            Collections.enumeration(Collections.list(super.getHeaderNames()).filterNot(::isExtensions))

        private fun isExtensions(name: String) = name.equals(EXTENSIONS_HEADER, ignoreCase = true)
    }

    private companion object {
        const val LIVE_PATTERN = "/v1/courses/*/games/tangerine-fisher/live"
        const val BINARY_BUFFER = 1024   // a binary message is never taken: its first part closes with 4008
        const val EXTENSIONS_HEADER = "Sec-WebSocket-Extensions"
    }
}
