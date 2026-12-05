package com.example.lib4gz.fisher.service

import com.example.lib4gz.common.utils.IdGenerator
import org.springframework.stereotype.Component

/**
 * This server's own name, made at boot and never set: the owning server a takeover writes into a game
 * row. A restart is a new name, so a game held before it is taken over again.
 */
@Component
class FisherServerName {
    val value: String = IdGenerator.generate("srv")
}
