package jp.simplespace.watch

import jp.simplespace.db.FeatureKey
import jp.simplespace.discord.OhagiBot
import jp.simplespace.discord.utils.simpleTitleAndDescriptionContainer
import jp.simplespace.guildFeatureService
import jp.simplespace.watchConfigService
import net.dv8tion.jda.api.Permission
import net.dv8tion.jda.api.entities.Guild
import net.dv8tion.jda.api.entities.Member
import net.dv8tion.jda.api.interactions.callbacks.IReplyCallback
import java.awt.Color

object WatchPermissions {
    fun isBotOwner(userId: String): Boolean {
        val client = OhagiBot.commandClient
        return client.ownerId == userId || (client.coOwnerIds?.contains(userId) == true)
    }

    fun isFeatureEnabled(guildId: String): Boolean =
        guildFeatureService.isEnabled(guildId, FeatureKey.WATCH_SYSTEM)

    fun isActiveNonHiddenWatchedTarget(guildId: String, userId: String): Boolean {
        val target = watchConfigService.getTarget(guildId, userId, activeOnly = true) ?: return false
        return !watchConfigService.isHiddenTarget(target.id)
    }

    fun isGuildWatchAdmin(guild: Guild, member: Member): Boolean {
        if (isBotOwner(member.id)) return true
        // 通常の監視対象ユーザーはサーバー管理権限や管理者ロールを持っていてもWatch管理操作不可
        // （隠れ監視対象は他者・一般設定へのコマンド利用を許可し、自分自身に関する操作のみ自己保護でブロックする）
        if (isActiveNonHiddenWatchedTarget(guild.id, member.id)) return false
        if (member.hasPermission(Permission.ADMINISTRATOR) || member.hasPermission(Permission.BAN_MEMBERS)) {
            return true
        }
        val managerRoleId = watchConfigService.getOrCreateConfig(guild.id).managerRoleId ?: return false
        return member.roles.any { it.id == managerRoleId }
    }

    /**
     * 監視対象者本人が自分自身に有利な管理操作を行うことを防ぐ（Botオーナーは例外的に介入可能）。
     */
    fun isSelfProtectionBlocked(actorUserId: String, targetUserId: String): Boolean {
        if (isBotOwner(actorUserId)) return false
        return actorUserId == targetUserId
    }

    fun ensureFeatureEnabledOrReply(event: IReplyCallback, guild: Guild?): Boolean {
        if (guild == null) {
            event.replyComponents(
                simpleTitleAndDescriptionContainer("利用できません", "このコマンドはサーバー内でのみ実行できます。", Color.RED)
            ).useComponentsV2().setEphemeral(true).queue()
            return false
        }
        if (!isFeatureEnabled(guild.id)) {
            event.replyComponents(
                simpleTitleAndDescriptionContainer(
                    "機能が無効です",
                    "このサーバーではメンバー監視機能（`watch_system`）が有効化されていません。\nボット管理者に `/mod feature enable` での有効化を依頼してください。",
                    Color.RED,
                )
            ).useComponentsV2().setEphemeral(true).queue()
            return false
        }
        return true
    }

    fun ensureAdminOrReply(event: IReplyCallback, guild: Guild, member: Member?): Boolean {
        if (member != null && !isBotOwner(member.id)) {
            val activeTarget = watchConfigService.getTarget(guild.id, member.id, activeOnly = true)
            if (activeTarget != null && !watchConfigService.isHiddenTarget(activeTarget.id)) {
                event.replyComponents(
                    simpleTitleAndDescriptionContainer(
                        "操作できません",
                        "監視対象ユーザーに指定されているため、サーバーの管理権限がある場合でも Watch システムの設定・ルール・管理操作を行うことはできません。",
                        Color.RED,
                    )
                ).useComponentsV2().setEphemeral(true).queue()
                return false
            }
        }
        if (member == null || !isGuildWatchAdmin(guild, member)) {
            event.replyComponents(
                simpleTitleAndDescriptionContainer(
                    "権限がありません",
                    "この操作を行うには `BAN_MEMBERS` / `ADMINISTRATOR` 権限、またはサーバー設定の監視管理者ロールが必要です。",
                    Color.RED,
                )
            ).useComponentsV2().setEphemeral(true).queue()
            return false
        }
        return true
    }
}
