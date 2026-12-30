package com.example.lib4gz.admin.controller

import com.example.lib4gz.admin.model.*
import com.example.lib4gz.admin.service.AdminService
import com.example.lib4gz.admin.service.AnnouncementService
import com.example.lib4gz.common.config.common.PZRequestHeader
import com.example.lib4gz.common.paging.CursorPage
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.*
import reactor.core.publisher.Mono

/** `security.json` lets only the ADMIN role reach `/v1/admin`. */
@RestController
@RequestMapping("/v1/admin")
class AdminController(
    private val adminService: AdminService,
    private val announcementService: AnnouncementService
) {

    @GetMapping("/overview")
    fun overview(): Mono<OverviewResponse> = adminService.overview()

    @GetMapping("/users")
    fun people(
        @RequestParam(required = false) role: String?,
        @RequestParam(required = false) filter: String?,
        @RequestParam(required = false) q: String?,
        @RequestParam(required = false) limit: String?,
        @RequestParam(required = false) cursor: String?
    ): Mono<CursorPage<AdminUserResponse>> = adminService.people(role, filter, q, limit, cursor)

    @GetMapping("/users/{id}")
    fun person(@PathVariable id: String): Mono<AdminUserDetailResponse> = adminService.person(id)

    @PutMapping("/users/{id}/teacher")
    fun grantTeacher(@PathVariable id: String, @RequestHeader(PZRequestHeader.USER_ID) adminId: String): Mono<AdminUserDetailResponse> =
        adminService.setTeacher(adminId, id, true)

    @DeleteMapping("/users/{id}/teacher")
    fun removeTeacher(@PathVariable id: String, @RequestHeader(PZRequestHeader.USER_ID) adminId: String): Mono<AdminUserDetailResponse> =
        adminService.setTeacher(adminId, id, false)

    @PutMapping("/users/{id}/block")
    fun block(@PathVariable id: String, @RequestHeader(PZRequestHeader.USER_ID) adminId: String): Mono<AdminUserDetailResponse> =
        adminService.setBlocked(adminId, id, true)

    @DeleteMapping("/users/{id}/block")
    fun unblock(@PathVariable id: String, @RequestHeader(PZRequestHeader.USER_ID) adminId: String): Mono<AdminUserDetailResponse> =
        adminService.setBlocked(adminId, id, false)

    @GetMapping("/actions")
    fun actions(
        @RequestParam(required = false) limit: String?,
        @RequestParam(required = false) cursor: String?
    ): Mono<CursorPage<AdminActionResponse>> = adminService.actions(limit, cursor)

    @GetMapping("/announcements")
    fun announcements(
        @RequestParam(required = false) limit: String?,
        @RequestParam(required = false) cursor: String?
    ): Mono<CursorPage<AnnouncementResponse>> = announcementService.page(limit, cursor)

    @PostMapping("/announcements")
    @ResponseStatus(HttpStatus.CREATED)
    fun createAnnouncement(
        @RequestBody request: CreateAnnouncementRequest,
        @RequestHeader(PZRequestHeader.USER_ID) adminId: String
    ): Mono<AnnouncementResponse> = announcementService.create(adminId, request)

    @PostMapping("/announcements/{id}/end")
    fun endAnnouncement(
        @PathVariable id: String,
        @RequestHeader(PZRequestHeader.USER_ID) adminId: String
    ): Mono<AnnouncementResponse> = announcementService.end(adminId, id)
}
