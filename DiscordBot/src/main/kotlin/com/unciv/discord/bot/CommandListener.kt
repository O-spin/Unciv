package com.unciv.discord.bot

import com.unciv.discord.model.AddIdResult
import com.unciv.discord.model.DrawProposal
import com.unciv.discord.model.GamePreset
import com.unciv.discord.model.GameProposal
import com.unciv.discord.model.RegisterResult
import com.unciv.discord.model.TrackedGame
import com.unciv.discord.service.GameManager
import com.unciv.discord.service.GameTimerInfo
import com.unciv.discord.service.PlayerManager
import com.unciv.discord.service.StorageService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import net.dv8tion.jda.api.Permission
import net.dv8tion.jda.api.components.actionrow.ActionRow
import net.dv8tion.jda.api.components.buttons.Button
import net.dv8tion.jda.api.entities.User
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent
import net.dv8tion.jda.api.events.interaction.component.ButtonInteractionEvent
import net.dv8tion.jda.api.hooks.ListenerAdapter
import net.dv8tion.jda.api.interactions.Interaction
import net.dv8tion.jda.api.requests.RestAction
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

private const val ADMIN_REQUIRED_MESSAGE = "❌ You must be an Administrator to use this command!"
private const val START_GAME_FAILED_MESSAGE = "❌ Failed to generate map or upload game to server."
private const val DRAW_EXPIRED_MESSAGE = "❌ This draw proposal has expired or already been resolved."
private const val GAME_EXPIRED_MESSAGE = "❌ This game proposal has expired or already been resolved."
private const val NOT_AN_ALIVE_PLAYER_MESSAGE = "❌ You are not an alive player in this game!"
private const val NOT_INVITED_TO_GAME_MESSAGE = "❌ You are not invited to this game!"
private const val UNCIV_ID_TAKEN_MESSAGE = "❌ That Unciv ID is already registered by another player!"
private const val DEFAULT_NATION = "Random"
private const val DEFAULT_MAP_SIZE = "Auto"
private const val DEFAULT_MAP_TYPE = "Pangaea"
private const val DEFAULT_DIFFICULTY = "King"
private const val DEFAULT_CITY_STATES = "1x"
private const val GAME_ACCEPT_PREFIX = "game_accept:"
private const val GAME_DECLINE_PREFIX = "game_decline:"
private const val DRAW_ACCEPT_PREFIX = "draw_accept:"
private const val DRAW_DECLINE_PREFIX = "draw_decline:"
private const val OPTION_USER = "user"
private const val OPTION_GAME_ID = "game_id"
private const val OPTION_UNCIV_ID = "unciv_id"
private const val NANOS_PER_MILLIS = 1_000_000L
private const val MAX_INTERACTION_AGE_MS = 3_000L

private sealed interface PlayersParseResult {
    data class Valid(val players: List<ProposalPlayerInput>) : PlayersParseResult
    data class Invalid(val entry: String, val discordIdText: String) : PlayersParseResult
}

private data class ProposalPlayerInput(
    val discordId: Long?,
    val uncivId: String,
    val nation: String
)

private fun SlashCommandInteractionEvent.stringOption(name: String): String? = getOption(name)?.asString
private fun SlashCommandInteractionEvent.intOption(name: String): Int? = getOption(name)?.asInt
private fun SlashCommandInteractionEvent.boolOption(name: String): Boolean? = getOption(name)?.asBoolean
private fun SlashCommandInteractionEvent.userOption(name: String): User? = getOption(name)?.asUser

private fun interactionAgeMillis(interaction: Interaction): Long =
    System.currentTimeMillis() - interaction.timeCreated.toInstant().toEpochMilli()

private fun elapsedMillis(startNanos: Long): Long =
    (System.nanoTime() - startNanos) / NANOS_PER_MILLIS

private fun logHandlerTiming(label: String, startNanos: Long) {
    println("⏱️ [Command timing] $label handler completed in ${elapsedMillis(startNanos)} ms")
}

private fun logDeferredTiming(label: String, startNanos: Long, deferMillis: Long) {
    println(
        "⏱️ [Command timing] $label completed in ${elapsedMillis(startNanos)} ms " +
            "(defer acknowledged in $deferMillis ms)"
    )
}

internal class ProposalStore {
    val activeDrawProposals = ConcurrentHashMap<String, DrawProposal>()
    val activeGameProposals = ConcurrentHashMap<String, GameProposal>()
    private val backgroundScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private suspend fun <T> RestAction<T>.queueAndAwait(): T =
        suspendCancellableCoroutine { continuation ->
            queue(
                { result -> continuation.resume(result) },
                { throwable -> continuation.resumeWithException(throwable) }
            )
        }

    fun runDeferred(
        event: SlashCommandInteractionEvent,
        ephemeral: Boolean = false,
        block: suspend () -> Unit
    ) {
        backgroundScope.launch {
            val startNanos = System.nanoTime()
            try {
                event.deferReply(ephemeral).queueAndAwait()
                val deferMillis = elapsedMillis(startNanos)
                block()
                logDeferredTiming("Deferred slash command '${event.name}'", startNanos, deferMillis)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                println(
                    "❌ Failed to handle deferred command '${event.name}' " +
                        "after ${elapsedMillis(startNanos)} ms: ${e.message}"
                )
                e.printStackTrace()
            }
        }
    }

    fun runDeferredEdit(
        event: ButtonInteractionEvent,
        block: suspend () -> Unit
    ) {
        backgroundScope.launch {
            val startNanos = System.nanoTime()
            val componentId = event.button.customId ?: "unknown"
            try {
                event.deferEdit().queueAndAwait()
                val deferMillis = elapsedMillis(startNanos)
                block()
                logDeferredTiming("Deferred button interaction '$componentId'", startNanos, deferMillis)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                println(
                    "❌ Failed to handle deferred button interaction '$componentId' " +
                        "after ${elapsedMillis(startNanos)} ms: ${e.message}"
                )
                e.printStackTrace()
            }
        }
    }
}

private val slashCommandHandlers: Map<String, (ProposalStore, SlashCommandInteractionEvent) -> Unit> = mapOf(
    "ping" to { _, event -> handlePing(event) },
    "register" to { _, event -> handleRegister(event) },
    "unregister" to { _, event -> handleUnregister(event) },
    "changeuncivid" to { _, event -> handleChangeUncivId(event) },
    "elo" to { _, event -> handleElo(event) },
    "leaderboard" to { _, event -> handleLeaderboard(event) },
    "presetstats" to { _, event -> handlePresetStats(event) },
    "tokens" to { _, event -> handleTokens(event) },
    "startgame" to { store, event -> handleStartGame(store, event) },
    "listpresets" to { _, event -> handleListPresets(event) },
    "admincreatepreset" to { _, event -> handleAdminCreatePreset(event) },
    "admindeletepreset" to { _, event -> handleAdminDeletePreset(event) },
    "admingametimer" to { store, event -> handleAdminGameTimer(store, event) },
    "adminbackup" to { store, event -> handleAdminBackup(store, event) },
    "adminresetdata" to { store, event -> handleAdminResetData(store, event) },
    "adminregisterother" to { _, event -> handleAdminRegisterOther(event) },
    "adminunregisteruser" to { _, event -> handleAdminUnregisterUser(event) },
    "adminsetelo" to { _, event -> handleAdminSetElo(event) },
    "adminaddelo" to { _, event -> handleAdminAddElo(event) },
    "adminaddtokens" to { _, event -> handleAdminAddTokens(event) },
    "adminremovetokens" to { _, event -> handleAdminRemoveTokens(event) },
    "adminskipturn" to { store, event -> handleAdminSkipTurn(store, event) },
    "draw" to { store, event -> handleDraw(store, event) },
    "adminresignplayer" to { store, event -> handleAdminResignPlayer(store, event) }
)

class CommandListener : ListenerAdapter() {
    private val proposals = ProposalStore()

    override fun onSlashCommandInteraction(event: SlashCommandInteractionEvent) {
        val eventAgeMillis = interactionAgeMillis(event)
        if (eventAgeMillis > MAX_INTERACTION_AGE_MS) {
            println(
                "⚠️ Slash command '${event.name}' is too old and will be ignored " +
                    "(age: $eventAgeMillis ms)"
            )
            return
        }

        val startNanos = System.nanoTime()
        try {
            if (event.name.startsWith("admin") && !isAdmin(event)) {
                event.reply(ADMIN_REQUIRED_MESSAGE).setEphemeral(true).queue()
                return
            }
            slashCommandHandlers[event.name]?.invoke(proposals, event)
        } finally {
            logHandlerTiming("Slash command '${event.name}'", startNanos)
        }
    }

    override fun onButtonInteraction(event: ButtonInteractionEvent) {
        val componentId = event.button.customId ?: "unknown"
        val eventAgeMillis = interactionAgeMillis(event)
        if (eventAgeMillis > MAX_INTERACTION_AGE_MS) {
            println(
                "⚠️ Button interaction '$componentId' is too old and will be ignored " +
                    "(age: $eventAgeMillis ms)"
            )
            return
        }

        val startNanos = System.nanoTime()
        try {
            dispatchButtonInteraction(proposals, event)
        } finally {
            logHandlerTiming("Button interaction '$componentId'", startNanos)
        }
    }
}

private fun isAdmin(event: SlashCommandInteractionEvent): Boolean {
    val member = event.member ?: return false
    if (member.hasPermission(Permission.ADMINISTRATOR)) return true
    return member.roles.any { role ->
        role.name.equals("Administrator", ignoreCase = true) || role.name.equals("Admin", ignoreCase = true)
    }
}

private fun dispatchButtonInteraction(store: ProposalStore, event: ButtonInteractionEvent) {
    val componentId = event.button.customId ?: return
    when {
        componentId.startsWith(GAME_ACCEPT_PREFIX) ->
            handleGameAccept(store, event, componentId.substringAfter(":"))
        componentId.startsWith(GAME_DECLINE_PREFIX) ->
            handleGameDecline(store, event, componentId.substringAfter(":"))
        componentId.startsWith(DRAW_ACCEPT_PREFIX) ->
            handleDrawAccept(store, event, componentId.substringAfter(":"))
        componentId.startsWith(DRAW_DECLINE_PREFIX) ->
            handleDrawDecline(store, event, componentId.substringAfter(":"))
    }
}

private fun parseProposalPlayers(playersInput: String): PlayersParseResult {
    val validPlayers = mutableListOf<ProposalPlayerInput>()
    for (entry in splitPlayerEntries(playersInput)) {
        val discordIdText = parseDiscordIdText(entry)
        val discordId = discordIdText.toLongOrNull()
        val playerEntry = discordId?.let { PlayerManager.getPlayer(DiscordBot.data, it) }
        val uncivId = playerEntry?.uncivId
        if (uncivId.isNullOrBlank()) {
            return PlayersParseResult.Invalid(entry, discordIdText)
        }
        validPlayers.add(ProposalPlayerInput(discordId, uncivId, parseNation(entry)))
    }
    return PlayersParseResult.Valid(validPlayers)
}

private fun splitPlayerEntries(playersInput: String): List<String> =
    playersInput.split(",").filter { it.isNotEmpty() }

private fun parseDiscordIdText(entry: String): String =
    entry.substringBefore(":")
        .removePrefix(" ").removeSuffix(" ").removePrefix("<@").removeSuffix(">")

private fun parseNation(entry: String): String {
    if (!entry.contains(":")) return DEFAULT_NATION
    return entry.substringAfter(":").trim().takeIf { it.isNotBlank() } ?: DEFAULT_NATION
}

private fun buildInvitedDiscordIds(players: List<ProposalPlayerInput>, proposerId: Long): MutableSet<Long> {
    val invited = players.mapNotNull { it.discordId }.toMutableSet()
    invited.add(proposerId)
    return invited
}

private fun buildPlayerNations(players: List<ProposalPlayerInput>, proposerId: Long): Map<Long, String> {
    val nations = mutableMapOf<Long, String>()
    for (player in players) {
        val discordId = player.discordId ?: continue
        nations[discordId] = player.nation
    }
    nations[proposerId] = nations[proposerId] ?: DEFAULT_NATION
    return nations
}

private fun mapProposalPlayersInput(playersInput: String): String =
    splitPlayerEntries(playersInput).joinToString(",") { mapProposalPlayerEntry(it) }

private fun mapProposalPlayerEntry(entry: String): String {
    val discordIdText = parseDiscordIdText(entry)
    val playerEntry = discordIdText.toLongOrNull()?.let { PlayerManager.getPlayer(DiscordBot.data, it) }
    val uncivId = playerEntry?.uncivId ?: entry
    return if (entry.contains(":")) "$uncivId:${entry.substringAfter(":").trim()}" else uncivId
}

private fun buildGameProposalText(proposal: GameProposal, accepted: Int, total: Int): String {
    return buildString {
        appendLine("🎮 **New Unciv Game Proposal** by <@${proposal.proposerId}>!")
        proposal.presetName?.let { appendLine("• **Preset:** `${it}`") }
        appendLine("• **Players & Civilizations:**")
        for (id in proposal.invitedDiscordIds) {
            val status = if (proposal.acceptedDiscordIds.contains(id)) "✅ Accepted" else "⏳ Pending"
            val nation = proposal.playerNations[id] ?: DEFAULT_NATION
            appendLine("  - <@$id> ($nation) — $status")
        }
        appendLine("• **Map Size:** ${proposal.mapSize ?: DEFAULT_MAP_SIZE}")
        appendLine("• **Map Type:** ${proposal.mapType ?: DEFAULT_MAP_TYPE}")
        appendLine("• **Difficulty:** ${proposal.difficulty ?: DEFAULT_DIFFICULTY}")
        appendLine("• **City-States:** ${proposal.cityStates ?: DEFAULT_CITY_STATES}")
        appendLine("• **Strategic Balance:** ${enabledLabel(proposal.strategicBalance ?: true)}")
        appendLine("• **Legendary Start:** ${enabledLabel(proposal.legendaryStart ?: false)}")
        appendLine("• **World Wrap:** ${enabledLabel(proposal.worldWrap ?: true)}")
        appendLine("• **Turn Skip Limit:** ${proposal.skipTurnHours ?: 12}h")
        appendLine("• **Auto-Resign Limit:** ${proposal.averageTurnTimeHours ?: 6}h")
        appendLine()
        append("All invited players must accept ($accepted/$total accepted).")
    }
}

private fun enabledLabel(enabled: Boolean): String = if (enabled) "Enabled" else "Disabled"

private fun buildGameProposalButtons(proposalId: String, accepted: Int, total: Int): ActionRow =
    ActionRow.of(
        Button.success("${GAME_ACCEPT_PREFIX}$proposalId", "Accept Game ($accepted/$total)"),
        Button.danger("${GAME_DECLINE_PREFIX}$proposalId", "Decline Game")
    )

private fun buildDrawButtons(gameId: String, accepted: Int, total: Int): ActionRow =
    ActionRow.of(
        Button.success("${DRAW_ACCEPT_PREFIX}$gameId", "Accept Draw ($accepted/$total)"),
        Button.danger("${DRAW_DECLINE_PREFIX}$gameId", "Decline Draw")
    )

private fun drawProposalMessage(gameId: String, accepted: Int, total: Int, proposerMention: String? = null): String {
    val proposedBy = if (proposerMention != null) " by $proposerMention" else ""
    return "🤝 **Draw Proposed**$proposedBy for game `$gameId`.\nAll alive players must agree ($accepted/$total accepted)."
}

private fun drawResolvedMessage(gameId: String): String =
    "🏆 **All alive players agreed to a draw!** ELO scores have been updated (players who lost earlier are treated as losers) and game `$gameId` is now inactive."

private fun formatTimerInfo(timerInfo: GameTimerInfo): String {
    val avgMinutes = timerInfo.currentPlayerAvgTurnTimeSeconds / 60
    val avgSeconds = timerInfo.currentPlayerAvgTurnTimeSeconds % 60
    return buildString {
        appendLine("⏱️ **Game Timer Info for `${timerInfo.gameId}`**:")
        appendLine("• Current Player: **${timerInfo.currentPlayerCiv}** (ID: `${timerInfo.currentPlayerId}`)")
        appendLine("• Turn Active Time: **${timerInfo.minutesActive} minutes**")
        appendLine("• Skip Turn Limit: **${timerInfo.minutesUntilSkipTurn} minutes**")
        appendLine("• Remaining Force Resign Time: **${timerInfo.playerMinutesBeforeForceResign} minutes**")
        appendLine("• Target Auto-Resign Avg: **${timerInfo.averageTurnTimeForAutoresignHours} hours**")
        append("• Current Player Avg Turn Time: **${avgMinutes}m ${avgSeconds}s** (${timerInfo.currentPlayerTurnsPlayedAsHuman} turns played)")
    }
}

private fun formatPresetSummary(preset: GamePreset): String = buildString {
    append("• **`${preset.name}`**: ")
    append("Map: ${preset.mapSize ?: DEFAULT_MAP_SIZE}, ")
    append("Type: ${preset.mapType ?: DEFAULT_MAP_TYPE}, ")
    append("Difficulty: ${preset.difficulty ?: DEFAULT_DIFFICULTY}, ")
    append("City-States: ${preset.cityStates ?: DEFAULT_CITY_STATES}, ")
    append("Strategic Balance: ${preset.strategicBalance ?: true}, ")
    append("Legendary Start: ${preset.legendaryStart ?: false}, ")
    append("World Wrap: ${preset.worldWrap ?: true}, ")
    append("Skip: ${preset.skipTurnHours ?: 12}h, ")
    append("Auto-Resign: ${preset.averageTurnTimeHours ?: 4}h")
}

private fun formatBackupList(backups: List<String>): String =
    backups.joinToString("\n") { "• `$it`" }

private fun notRegisteredMessage(user: User): String = "❌ ${user.asMention} is not registered."

private fun handlePing(event: SlashCommandInteractionEvent) {
    event.reply("🏓 Pong!").setEphemeral(true).queue()
}

private fun handleRegister(event: SlashCommandInteractionEvent) {
    val uncivId = event.stringOption(OPTION_UNCIV_ID)
    val replyText = when (PlayerManager.registerUser(DiscordBot.data, event.user.idLong, uncivId, event.user.effectiveName)) {
        RegisterResult.SUCCESS -> if (uncivId != null) {
            "✅ You are now registered with Unciv ID **$uncivId**, ${event.user.asMention}!"
        } else {
            "✅ You are now registered, ${event.user.asMention}!"
        }
        RegisterResult.ALREADY_REGISTERED -> "⚠️ You are already registered!"
        RegisterResult.UNCIV_ID_TAKEN -> UNCIV_ID_TAKEN_MESSAGE
    }
    event.reply(replyText).setEphemeral(true).queue()
}

private fun handleUnregister(event: SlashCommandInteractionEvent) {
    val success = PlayerManager.unregisterUser(DiscordBot.data, event.user.idLong)
    val message = if (success) {
        "✅ You have been successfully unregistered from the bot."
    } else {
        "⚠️ You are not registered yet!"
    }
    event.reply(message).setEphemeral(true).queue()
}

private fun handleChangeUncivId(event: SlashCommandInteractionEvent) {
    val uncivId = event.stringOption(OPTION_UNCIV_ID) ?: return
    val replyText = when (PlayerManager.changeUncivId(DiscordBot.data, event.user.idLong, uncivId)) {
        AddIdResult.SUCCESS -> "✅ Successfully changed your Unciv ID to **$uncivId**!"
        AddIdResult.NOT_REGISTERED -> "❌ You are not registered yet. Use `/register` first!"
        AddIdResult.ALREADY_HAS_ID -> "⚠️ You already have this Unciv ID linked to your account."
        AddIdResult.UNCIV_ID_TAKEN -> UNCIV_ID_TAKEN_MESSAGE
    }
    event.reply(replyText).setEphemeral(true).queue()
}

private fun handleElo(event: SlashCommandInteractionEvent) {
    val user = event.userOption(OPTION_USER) ?: event.user
    val player = PlayerManager.getPlayer(DiscordBot.data, user.idLong, user.effectiveName)
    val username = player?.discordName ?: user.effectiveName
    val message = if (player != null) {
        "⭐ **$username** has **${player.elo} ELO**"
    } else {
        "❌ **${user.asMention}** is not registered. Use `/register` first!"
    }
    event.reply(message).queue()
}

private fun handleLeaderboard(event: SlashCommandInteractionEvent) {
    val board = PlayerManager.leaderboard(DiscordBot.data)
    val message = if (board.isNotEmpty()) "🏅 **Top 10 Players**\n$board" else "❌ No players registered yet!"
    event.reply(message).queue()
}

private fun handlePresetStats(event: SlashCommandInteractionEvent) {
    val stats = PlayerManager.getPresetUsageStats(DiscordBot.data)
    event.reply("📊 **Game Preset Usage Statistics**:\n$stats").queue()
}

private fun handleTokens(event: SlashCommandInteractionEvent) {
    val user = event.userOption(OPTION_USER) ?: event.user
    val tokens = PlayerManager.getTokens(DiscordBot.data, user.idLong)
    val message = if (tokens != null) {
        "🎟️ ${user.asMention} has **$tokens tokens**."
    } else {
        "❌ ${user.asMention} is not registered. Use `/register` first!"
    }
    event.reply(message).queue()
}

private fun handleStartGame(store: ProposalStore, event: SlashCommandInteractionEvent) {
    val playersInput = event.stringOption("players") ?: return
    val presetName = event.stringOption("preset")
    val preset = presetName?.let { PlayerManager.getPreset(DiscordBot.data, it) }
    if (presetName != null && preset == null) {
        event.reply("❌ Preset **`$presetName`** not found! Use `/listpresets` to see available presets.")
            .setEphemeral(true)
            .queue()
        return
    }
    val players = when (val parseResult = parseProposalPlayers(playersInput)) {
        is PlayersParseResult.Invalid -> {
            val message = "❌ Player `<@${parseResult.discordIdText}>` (or `${parseResult.entry}`) is not registered " +
                "or has no linked Unciv ID! All players must use `/register` before starting a game."
            event.reply(message).setEphemeral(true).queue()
            return
        }
        is PlayersParseResult.Valid -> parseResult.players
    }
    val proposerId = event.user.idLong
    val proposalId = UUID.randomUUID().toString()
    val proposal = GameProposal(
        proposalId = proposalId,
        proposerId = proposerId,
        playersInput = playersInput,
        playerNations = buildPlayerNations(players, proposerId),
        presetName = preset?.name ?: presetName,
        mapSize = event.stringOption("map_size") ?: preset?.mapSize,
        mapType = event.stringOption("map_type") ?: preset?.mapType,
        difficulty = event.stringOption("difficulty") ?: preset?.difficulty,
        cityStates = event.stringOption("city_states") ?: preset?.cityStates,
        strategicBalance = event.boolOption("strategic_balance") ?: preset?.strategicBalance,
        legendaryStart = event.boolOption("legendary_start") ?: preset?.legendaryStart,
        worldWrap = event.boolOption("world_wrap") ?: preset?.worldWrap,
        skipTurnHours = event.intOption("skip_turn_hours") ?: preset?.skipTurnHours,
        averageTurnTimeHours = event.intOption("average_time_autoresign_hours") ?: preset?.averageTurnTimeHours,
        invitedDiscordIds = buildInvitedDiscordIds(players, proposerId),
        acceptedDiscordIds = mutableSetOf(proposerId)
    )
    store.activeGameProposals[proposalId] = proposal
    val accepted = proposal.acceptedDiscordIds.size
    val total = proposal.invitedDiscordIds.size
    if (accepted >= total) {
        store.activeGameProposals.remove(proposalId)
        store.runDeferred(event) { replyStartedGame(event, proposal) }
        return
    }
    event.reply(buildGameProposalText(proposal, accepted, total))
        .addComponents(buildGameProposalButtons(proposalId, accepted, total))
        .queue()
}

private fun handleListPresets(event: SlashCommandInteractionEvent) {
    val text = buildString {
        appendLine("📋 **Available Game Presets:**")
        for (preset in PlayerManager.listPresets(DiscordBot.data)) {
            appendLine(formatPresetSummary(preset))
        }
    }
    event.reply(text).queue()
}

private fun handleAdminCreatePreset(event: SlashCommandInteractionEvent) {
    val name = event.stringOption("name") ?: return
    val preset = GamePreset(
        name = name,
        mapSize = event.stringOption("map_size"),
        mapType = event.stringOption("map_type"),
        difficulty = event.stringOption("difficulty"),
        cityStates = event.stringOption("city_states"),
        strategicBalance = event.boolOption("strategic_balance"),
        legendaryStart = event.boolOption("legendary_start"),
        worldWrap = event.boolOption("world_wrap"),
        skipTurnHours = event.intOption("skip_turn_hours"),
        averageTurnTimeHours = event.intOption("average_time_autoresign_hours")
    )
    PlayerManager.createPreset(DiscordBot.data, preset)
    event.reply("✅ Successfully created/updated game preset **`$name`**!").setEphemeral(true).queue()
}

private fun handleAdminDeletePreset(event: SlashCommandInteractionEvent) {
    val name = event.stringOption("name") ?: return
    val success = PlayerManager.deletePreset(DiscordBot.data, name)
    val message = if (success) {
        "✅ Successfully deleted custom preset **`$name`**!"
    } else {
        "❌ Custom preset **`$name`** not found."
    }
    event.reply(message).setEphemeral(true).queue()
}

private fun handleAdminGameTimer(store: ProposalStore, event: SlashCommandInteractionEvent) {
    val gameId = event.stringOption(OPTION_GAME_ID) ?: return
    store.runDeferred(event, ephemeral = true) {
        val timerInfo = GameManager.getGameTimerInfo(gameId, DiscordBot.trackedGamesData)
        val message = if (timerInfo != null) {
            formatTimerInfo(timerInfo)
        } else {
            "❌ Failed to fetch game timer info for game ID `$gameId`."
        }
        event.hook.editOriginal(message).queue()
    }
}

private fun handleAdminBackup(store: ProposalStore, event: SlashCommandInteractionEvent) {
    store.runDeferred(event, ephemeral = true) {
        val backups = StorageService.createBackup()
        val message = if (backups.isNotEmpty()) {
            "📦 Successfully created backups:\n" + formatBackupList(backups)
        } else {
            "⚠️ No data files found to back up."
        }
        event.hook.editOriginal(message).queue()
    }
}

private fun handleAdminResetData(store: ProposalStore, event: SlashCommandInteractionEvent) {
    store.runDeferred(event, ephemeral = true) {
        val backups = StorageService.resetData(DiscordBot.data, DiscordBot.trackedGamesData)
        val message = "🗑️ Bot data and tracked games have been reset!\n📦 Created safety backups before resetting:\n" +
            formatBackupList(backups)
        event.hook.editOriginal(message).queue()
    }
}

private fun handleAdminRegisterOther(event: SlashCommandInteractionEvent) {
    val user = event.userOption(OPTION_USER) ?: return
    val uncivId = event.stringOption(OPTION_UNCIV_ID)
    val replyText = when (PlayerManager.registerUser(DiscordBot.data, user.idLong, uncivId, user.effectiveName)) {
        RegisterResult.SUCCESS -> if (uncivId != null) {
            "✅ ${user.asMention} has been registered with Unciv ID **$uncivId**!"
        } else {
            "✅ ${user.asMention} has been registered!"
        }
        RegisterResult.ALREADY_REGISTERED -> "⚠️ ${user.asMention} is already registered!"
        RegisterResult.UNCIV_ID_TAKEN -> UNCIV_ID_TAKEN_MESSAGE
    }
    event.reply(replyText).setEphemeral(true).queue()
}

private fun handleAdminUnregisterUser(event: SlashCommandInteractionEvent) {
    val user = event.userOption(OPTION_USER) ?: return
    val success = PlayerManager.unregisterUser(DiscordBot.data, user.idLong)
    val message = if (success) {
        "✅ Successfully unregistered ${user.asMention}."
    } else {
        "⚠️ ${user.asMention} is not registered."
    }
    event.reply(message).setEphemeral(true).queue()
}

private fun handleAdminSetElo(event: SlashCommandInteractionEvent) {
    val user = event.userOption(OPTION_USER) ?: return
    val value = event.intOption("value") ?: return
    val message = if (PlayerManager.setElo(DiscordBot.data, user.idLong, value)) {
        "✅ Set ${user.asMention}'s ELO to **$value**"
    } else {
        notRegisteredMessage(user)
    }
    event.reply(message).queue()
}

private fun handleAdminAddElo(event: SlashCommandInteractionEvent) {
    val user = event.userOption(OPTION_USER) ?: return
    val delta = event.intOption("value") ?: return
    val message = if (PlayerManager.addElo(DiscordBot.data, user.idLong, delta)) {
        "✅ Added **$delta** ELO to ${user.asMention}"
    } else {
        notRegisteredMessage(user)
    }
    event.reply(message).queue()
}

private fun handleAdminAddTokens(event: SlashCommandInteractionEvent) {
    val user = event.userOption(OPTION_USER) ?: return
    val amount = event.intOption("amount") ?: return
    PlayerManager.addTokens(DiscordBot.data, user.idLong, amount)
    event.reply("✅ Added **$amount tokens** to ${user.asMention}.").queue()
}

private fun handleAdminRemoveTokens(event: SlashCommandInteractionEvent) {
    val user = event.userOption(OPTION_USER) ?: return
    val amount = event.intOption("amount") ?: return
    PlayerManager.removeTokens(DiscordBot.data, user.idLong, amount)
    event.reply("✅ Removed **$amount tokens** from ${user.asMention}.").queue()
}

private fun handleAdminSkipTurn(store: ProposalStore, event: SlashCommandInteractionEvent) {
    val gameId = event.stringOption(OPTION_GAME_ID) ?: return
    store.runDeferred(event) {
        val failure = GameManager.skipTurn(gameId)
        val message = if (failure == null) "✅ Skipped turn for game `$gameId`." else "❌ Failed to skip turn for game `$gameId`."
        event.hook.editOriginal(message).queue()
    }
}

private fun handleDraw(store: ProposalStore, event: SlashCommandInteractionEvent) {
    val gameId = event.stringOption(OPTION_GAME_ID) ?: return
    if (DiscordBot.trackedGamesData.games.none { it.gameId == gameId && it.status == "ACTIVE" }) {
        event.reply("❌ Game `$gameId` not found or is not active!").setEphemeral(true).queue()
        return
    }
    val alreadyActiveMessage = "⚠️ A draw proposal is already active for game `$gameId`!"
    if (store.activeDrawProposals.containsKey(gameId)) {
        event.reply(alreadyActiveMessage).setEphemeral(true).queue()
        return
    }
    store.runDeferred(event) { proposeDraw(store, event, gameId, alreadyActiveMessage) }
}

private fun proposeDraw(store: ProposalStore, event: SlashCommandInteractionEvent, gameId: String, alreadyActiveMessage: String) {
    val aliveDiscordIds = findAliveDiscordIds(gameId)
    if (aliveDiscordIds.isEmpty()) {
        event.hook.editOriginal("❌ No registered alive players found for game `$gameId`!").queue()
        return
    }
    if (!aliveDiscordIds.contains(event.user.idLong)) {
        event.hook.editOriginal(NOT_AN_ALIVE_PLAYER_MESSAGE).queue()
        return
    }
    val proposal = DrawProposal(gameId, aliveDiscordIds, mutableSetOf(event.user.idLong))
    if (store.activeDrawProposals.putIfAbsent(gameId, proposal) != null) {
        event.hook.editOriginal(alreadyActiveMessage).queue()
        return
    }
    val accepted = proposal.acceptedDiscordIds.size
    val total = proposal.aliveDiscordIds.size
    if (accepted >= total) {
        store.activeDrawProposals.remove(gameId)
        awardDrawElo(gameId)
        event.hook.editOriginal(drawResolvedMessage(gameId)).queue()
        return
    }
    event.hook.editOriginal(drawProposalMessage(gameId, accepted, total, event.user.asMention))
        .setComponents(buildDrawButtons(gameId, accepted, total))
        .queue()
}

private fun findAliveDiscordIds(gameId: String): Set<Long> =
    GameManager.getAliveHumanPlayers(gameId)
        .mapNotNull { gamePlayerId -> PlayerManager.findPlayerEntry(DiscordBot.data, gamePlayerId)?.userDiscordId }
        .toSet()

private fun awardDrawElo(gameId: String) {
    val trackedGame = DiscordBot.trackedGamesData.games.find { it.gameId == gameId } ?: return
    val alivePlayerIds = GameManager.getAliveHumanPlayers(gameId)
    PlayerManager.awardElo(DiscordBot.data, trackedGame, alivePlayerIds)
    trackedGame.status = "INACTIVE"
    StorageService.saveTrackedGames(DiscordBot.trackedGamesData)
    StorageService.saveData(DiscordBot.data)
}

private fun handleAdminResignPlayer(store: ProposalStore, event: SlashCommandInteractionEvent) {
    val gameId = event.stringOption(OPTION_GAME_ID) ?: return
    store.runDeferred(event) {
        val failure = GameManager.resignCurrentPlayer(gameId)
        val message = if (failure == null) {
            "✅ Resigned player for game `$gameId`."
        } else {
            "❌ Failed to resign player for game `$gameId`."
        }
        event.hook.editOriginal(message).queue()
    }
}

private fun handleGameAccept(store: ProposalStore, event: ButtonInteractionEvent, proposalId: String) {
    val proposal = store.activeGameProposals[proposalId]
    if (proposal == null) {
        event.reply(GAME_EXPIRED_MESSAGE).setEphemeral(true).queue()
        return
    }
    if (!proposal.invitedDiscordIds.contains(event.user.idLong)) {
        event.reply(NOT_INVITED_TO_GAME_MESSAGE).setEphemeral(true).queue()
        return
    }
    proposal.acceptedDiscordIds.add(event.user.idLong)
    val accepted = proposal.acceptedDiscordIds.size
    val total = proposal.invitedDiscordIds.size
    if (accepted >= total) {
        store.activeGameProposals.remove(proposalId)
        store.runDeferredEdit(event) {
            val trackedGame = startProposedGame(event.channel.idLong, proposal)
            val message = if (trackedGame != null) {
                "🏆 **All players accepted!** Successfully generated a new Unciv map and uploaded game to server!\n" +
                    "**Game ID:** `${trackedGame.gameId}`"
            } else {
                START_GAME_FAILED_MESSAGE
            }
            event.hook.editOriginal(message).setComponents().queue()
        }
    } else {
        store.runDeferredEdit(event) {
            event.hook.editOriginal(buildGameProposalText(proposal, accepted, total))
                .setComponents(buildGameProposalButtons(proposalId, accepted, total))
                .queue()
            event.hook.sendMessage("✅ You accepted the game proposal.").setEphemeral(true).queue()
        }
    }
}

private fun handleGameDecline(store: ProposalStore, event: ButtonInteractionEvent, proposalId: String) {
    val proposal = store.activeGameProposals.remove(proposalId)
    if (proposal == null) {
        event.reply(GAME_EXPIRED_MESSAGE).setEphemeral(true).queue()
        return
    }
    if (!proposal.invitedDiscordIds.contains(event.user.idLong)) {
        event.reply(NOT_INVITED_TO_GAME_MESSAGE).setEphemeral(true).queue()
        return
    }
    event.editMessage("❌ Game proposal was declined by ${event.user.asMention}.")
        .setComponents()
        .queue()
}

private fun replyStartedGame(event: SlashCommandInteractionEvent, proposal: GameProposal) {
    val trackedGame = startProposedGame(event.channel.idLong, proposal)
    val message = if (trackedGame != null) {
        "✅ Successfully generated a new Unciv map and uploaded game to server!\n**Game ID:** `${trackedGame.gameId}`"
    } else {
        START_GAME_FAILED_MESSAGE
    }
    event.hook.editOriginal(message).queue()
}

private fun handleDrawAccept(store: ProposalStore, event: ButtonInteractionEvent, gameId: String) {
    val proposal = store.activeDrawProposals[gameId]
    if (proposal == null) {
        event.reply(DRAW_EXPIRED_MESSAGE).setEphemeral(true).queue()
        return
    }
    if (!proposal.aliveDiscordIds.contains(event.user.idLong)) {
        event.reply(NOT_AN_ALIVE_PLAYER_MESSAGE).setEphemeral(true).queue()
        return
    }
    proposal.acceptedDiscordIds.add(event.user.idLong)
    val accepted = proposal.acceptedDiscordIds.size
    val total = proposal.aliveDiscordIds.size
    if (accepted >= total) {
        store.activeDrawProposals.remove(gameId)
        store.runDeferredEdit(event) {
            awardDrawElo(gameId)
            event.hook.editOriginal(drawResolvedMessage(gameId)).setComponents().queue()
        }
    } else {
        store.runDeferredEdit(event) {
            event.hook.editOriginal(drawProposalMessage(gameId, accepted, total))
                .setComponents(buildDrawButtons(gameId, accepted, total))
                .queue()
            event.hook.sendMessage("✅ You accepted the draw.").setEphemeral(true).queue()
        }
    }
}

private fun handleDrawDecline(store: ProposalStore, event: ButtonInteractionEvent, gameId: String) {
    val proposal = store.activeDrawProposals.remove(gameId)
    if (proposal == null) {
        event.reply(DRAW_EXPIRED_MESSAGE).setEphemeral(true).queue()
        return
    }
    if (!proposal.aliveDiscordIds.contains(event.user.idLong)) {
        event.reply(NOT_AN_ALIVE_PLAYER_MESSAGE).setEphemeral(true).queue()
        return
    }
    event.editMessage("❌ Draw proposal for game `$gameId` was declined by ${event.user.asMention}.")
        .setComponents()
        .queue()
}

private fun startProposedGame(channelId: Long, proposal: GameProposal): TrackedGame? {
    val trackedGame = GameManager.startGame(
        creatorDiscordId = proposal.proposerId,
        channelId = channelId,
        playersInput = mapProposalPlayersInput(proposal.playersInput),
        mapSizeStr = proposal.mapSize,
        mapTypeStr = proposal.mapType,
        difficultyStr = proposal.difficulty,
        cityStatesStr = proposal.cityStates,
        strategicBalance = proposal.strategicBalance,
        legendaryStart = proposal.legendaryStart,
        worldWrap = proposal.worldWrap,
        skipTurnHours = proposal.skipTurnHours,
        averageTurnTimeForAutoresignHours = proposal.averageTurnTimeHours,
        trackedGamesData = DiscordBot.trackedGamesData
    )
    if (trackedGame != null) {
        proposal.presetName?.let { PlayerManager.recordPresetUsage(DiscordBot.data, it) }
    }
    return trackedGame
}
