package top.maplex.sxitemaction.listener

import org.bukkit.Bukkit
import org.bukkit.Material
import org.bukkit.entity.Entity
import org.bukkit.entity.Player
import org.bukkit.event.Event
import org.bukkit.event.HandlerList
import org.bukkit.event.block.Action
import org.bukkit.event.block.BlockBreakEvent
import org.bukkit.event.block.BlockPlaceEvent
import org.bukkit.event.entity.EntityDamageByEntityEvent
import org.bukkit.event.entity.EntityDamageEvent
import org.bukkit.event.entity.EntityPickupItemEvent
import org.bukkit.event.player.PlayerDropItemEvent
import org.bukkit.event.player.PlayerQuitEvent
import org.bukkit.event.player.PlayerInteractEntityEvent
import org.bukkit.event.player.PlayerInteractEvent
import org.bukkit.event.player.PlayerAnimationEvent
import org.bukkit.event.player.PlayerItemBreakEvent
import org.bukkit.event.player.PlayerItemConsumeEvent
import org.bukkit.event.player.PlayerSwapHandItemsEvent
import org.bukkit.inventory.EquipmentSlot
import org.bukkit.inventory.ItemStack
import taboolib.common.platform.Schedule
import taboolib.common.platform.event.SubscribeEvent
import taboolib.common.platform.function.submit
import top.maplex.sxitemaction.action.ActionContext
import top.maplex.sxitemaction.action.ActionRepository
import top.maplex.sxitemaction.action.ActionTrigger
import top.maplex.sxitemaction.script.ScriptExecutor
import top.maplex.sxitemaction.sxitem.SXItemGateway
import java.lang.reflect.Method
import java.util.UUID
import java.util.concurrent.Executor

/**
 * 将 Bukkit 生命周期事件适配成统一物品动作。
 *
 * 每个处理器都使用事件实际携带的物品引用，尤其不把换手后的主副手物品混淆；
 * 这修正了参考实现中依赖当前背包状态而可能选错物品的风险。
 */
object ItemActionListener {

    /** Future 后续动作必须回到服务端主线程，避免 Kether 异步完成后直接访问 Bukkit 对象。 */
    private val mainThreadExecutor = Executor { task -> submit { task.run() } }

    @SubscribeEvent
    fun onInteract(event: PlayerInteractEvent) {
        if (event.hand != null && event.hand != EquipmentSlot.HAND) return
        val trigger = when (event.action) {
            Action.LEFT_CLICK_AIR, Action.LEFT_CLICK_BLOCK -> ActionTrigger.LEFT_CLICK
            Action.RIGHT_CLICK_AIR, Action.RIGHT_CLICK_BLOCK -> ActionTrigger.RIGHT_CLICK
            else -> return
        }
        dispatch(event.player, event.item, event, trigger)
    }

    @SubscribeEvent
    fun onInteractEntity(event: PlayerInteractEntityEvent) {
        if (event.hand != EquipmentSlot.HAND) return
        dispatch(event.player, event.player.inventory.itemInMainHand, event, ActionTrigger.RIGHT_CLICK_ENTITY)
    }

    /**
     * Bukkit 不会为左键实体产生 PlayerInteractEvent；客户端只发送挥手动作，且攻击事件还可能因
     * 无伤害、无敌帧或其他插件拦截而缺失。因此从挥手位置沿视线做短距离采样，命中实体时补发
     * LEFT_CLICK。采样只负责识别实体，实际攻击仍由 EntityDamageByEntityEvent 触发 ATTACK，避免重复。
     */
    @SubscribeEvent
    fun onAnimation(event: PlayerAnimationEvent) {
        val player = event.player
        if (findSwingTarget(player) == null) return
        dispatch(player, player.inventory.itemInMainHand, event, ActionTrigger.LEFT_CLICK)
    }

    @SubscribeEvent
    fun onAttack(event: EntityDamageByEntityEvent) {
        val player = event.damager as? Player ?: return
        dispatch(player, player.inventory.itemInMainHand, event, ActionTrigger.ATTACK)
    }

    /**
     * 受击时判断本次伤害是否被格挡。监听 EntityDamageEvent 而不是实体伤害子类，
     * 让方块爆炸等非实体来源也能进入判断；攻击方的 ATTACK 仍由 onAttack 处理，两者互不覆盖。
     */
    @SubscribeEvent
    fun onBlockSuccess(event: EntityDamageEvent) {
        val player = event.entity as? Player ?: return
        if (!isBlockedDamage(event, player)) return
        val item = blockingItem(player) ?: return
        dispatch(player, item, event, ActionTrigger.BLOCK_SUCCESS)
    }

    @SubscribeEvent
    fun onBlockBreak(event: BlockBreakEvent) =
        dispatch(event.player, event.player.inventory.itemInMainHand, event, ActionTrigger.BLOCK_BREAK)

    @SubscribeEvent
    fun onBlockPlace(event: BlockPlaceEvent) =
        dispatch(event.player, event.itemInHand, event, ActionTrigger.BLOCK_PLACE)

    @SubscribeEvent
    fun onItemBreak(event: PlayerItemBreakEvent) =
        dispatch(event.player, event.brokenItem, event, ActionTrigger.ITEM_BREAK)

    @SubscribeEvent
    fun onConsume(event: PlayerItemConsumeEvent) =
        dispatch(event.player, event.item, event, ActionTrigger.CONSUME)

    @SubscribeEvent
    fun onDrop(event: PlayerDropItemEvent) =
        dispatch(event.player, event.itemDrop.itemStack, event, ActionTrigger.DROP)

    @SubscribeEvent
    fun onPickup(event: EntityPickupItemEvent) {
        val player = event.entity as? Player ?: return
        dispatch(player, event.item.itemStack, event, ActionTrigger.PICKUP)
    }

    @SubscribeEvent
    fun onSwap(event: PlayerSwapHandItemsEvent) {
        event.mainHandItem?.let { dispatch(event.player, it, event, ActionTrigger.SWAP_TO_MAINHAND) }
        event.offHandItem?.let { dispatch(event.player, it, event, ActionTrigger.SWAP_TO_OFFHAND) }
    }

    /** 玩家退出后在线列表不再包含它，需要主动清理格挡状态，避免集合随会话累积。 */
    @SubscribeEvent
    fun onQuit(event: PlayerQuitEvent) {
        blockingPlayers.remove(event.player.uniqueId)
    }

    /**
     * Bukkit 没有举盾事件，因此按 tick 轮询格挡状态并只在上升沿触发一次，
     * 持续举盾不会重复执行。轮询也让盾牌在主手或副手、以及 1.21.5+ 由 blocks_attacks
     * 组件赋予格挡能力的物品都由服务端自己判定，不需要本插件猜测可格挡材质。
     *
     * 状态集合只在主线程访问：定时任务默认同步，退出事件也在主线程回调。
     */
    @Schedule(period = 1)
    fun onBlockingScan() {
        Bukkit.getOnlinePlayers().forEach { player ->
            val id = player.uniqueId
            if (!player.isBlocking) {
                blockingPlayers.remove(id)
                return@forEach
            }
            if (!blockingPlayers.add(id)) return@forEach
            val item = blockingItem(player) ?: return@forEach
            dispatch(player, item, BlockingEvent, ActionTrigger.BLOCKING)
        }
    }

    /**
     * 定时动作每秒对同一物品编号只执行一次，避免玩家堆叠多个同 ID 物品时意外倍增效果。
     * 扫描发生在主线程，因为脚本会直接接触 Bukkit 对象。
     */
    @Schedule(period = 20)
    fun onTimer() {
        Bukkit.getOnlinePlayers().forEach { player ->
            // 先逐槽清理到期物品，再对剩余物品按编号去重，防止同编号的另一件逃过有效期检查。
            ItemLifecycleListener.scanPlayer(player)
            ItemLifecycleListener.scanInventory(player.openInventory.topInventory, player)
            val visited = hashSetOf<String>()
            player.inventory.contents.filterNotNull().forEach { item ->
                val itemId = SXItemGateway.identify(item) ?: return@forEach
                if (visited.add(itemId)) {
                    dispatch(player, item, TimerEvent, ActionTrigger.TIMER)
                }
            }
        }
    }

    private fun dispatch(player: Player, item: ItemStack?, event: Event, trigger: ActionTrigger) {
        // 生命周期限制先于脚本生效；损坏回调允许读取零耐久快照，其他入口不可使用零耐久物品。
        if (!ItemLifecycleListener.allow(player, item, event, broken = trigger == ActionTrigger.ITEM_BREAK)) return
        val itemId = SXItemGateway.identify(item) ?: return
        val actualItem = item ?: return
        val config = SXItemGateway.itemConfig(actualItem) ?: return
        val definitions = ActionRepository.definitions(config, trigger, player)
        if (definitions.isEmpty()) return
        val sharedVariables = linkedMapOf<String, Any?>()
        val context = ActionContext(itemId, player, actualItem, event, trigger, sharedVariables)
        // 所有取消标记必须在事件处理器返回前应用，不能等待前序 Kether Future 完成。
        definitions.forEach(context::cancelIfRequired)
        val first = definitions.first()
        sharedVariables.putAll(first.variables)
        // 首动作必须在原始事件回调内启动，脚本才能在首次挂起前动态取消事件。
        definitions.drop(1).fold(ScriptExecutor.execute(first, context)) { chain, definition ->
            chain.thenComposeAsync({
                // 前一脚本可能等待到有效期之后，每次继续动作链都重新检查。
                if (ItemLifecycleListener.allow(player, actualItem, broken = trigger == ActionTrigger.ITEM_BREAK)) {
                    sharedVariables.putAll(definition.variables)
                    ScriptExecutor.execute(definition, context)
                } else {
                    java.util.concurrent.CompletableFuture.completedFuture<Any?>(null)
                }
            }, mainThreadExecutor)
        }
    }

    /**
     * 判断本次伤害是否真的被格挡下来。
     *
     * BLOCKING 伤害修正器是服务端自己算出的减免量，能读到时最准确：非零说明格挡生效，
     * 零说明虽然举着盾但这次伤害没被挡住（例如背后受击），此时不触发。只有在服务端完全
     * 不提供该修正器时才退回举盾状态判断，代价是这类服务端上背后受击也会算作格挡成功。
     */
    private fun isBlockedDamage(event: EntityDamageEvent, player: Player): Boolean {
        val reduction = runCatching {
            if (event.isApplicable(EntityDamageEvent.DamageModifier.BLOCKING)) {
                event.getDamage(EntityDamageEvent.DamageModifier.BLOCKING)
            } else {
                null
            }
        }.getOrNull()
        if (reduction != null) return reduction != 0.0
        return player.isBlocking
    }

    /**
     * 取得玩家正在用于格挡的物品。
     *
     * 优先读取服务端给出的"正在使用的物品"，它直接对应实际举起的那只手。该方法在旧版本
     * Bukkit 上不存在，此时退回主手优先的盾牌判定：原版右键也是先尝试主手，主手不可用才用副手。
     */
    private fun blockingItem(player: Player): ItemStack? {
        activeItem(player)?.let { return it }
        val mainHand = player.inventory.itemInMainHand
        if (isShield(mainHand)) return mainHand
        val offHand = player.inventory.itemInOffHand
        if (isShield(offHand)) return offHand
        return null
    }

    private fun activeItem(player: Player): ItemStack? {
        val method = activeItemMethod ?: return null
        val item = runCatching { method.invoke(player) as? ItemStack }.getOrNull() ?: return null
        return item.takeIf { it.type != Material.AIR }
    }

    /** 比较材质名而不是枚举常量，避免产物绑定某个版本的 Material 定义。 */
    private fun isShield(item: ItemStack?): Boolean = item != null && item.type.name == "SHIELD"

    /**
     * 以实体眼睛为起点进行有限距离射线采样。Bukkit 1.12 没有统一的实体射线 API，
     * 使用小半径邻域既兼容旧 API，也能覆盖玩家准星落在实体边缘的情况。
     */
    private fun findSwingTarget(player: Player): Entity? {
        val origin = player.eyeLocation
        val direction = origin.direction.normalize()
        val world = player.world
        var distance = 0.0
        while (distance <= SWING_TARGET_DISTANCE) {
            val point = origin.clone().add(direction.clone().multiply(distance))
            val target = world.getNearbyEntities(point, SWING_SAMPLE_RADIUS, SWING_SAMPLE_RADIUS, SWING_SAMPLE_RADIUS)
                .asSequence()
                .filter { it != player && !it.isDead }
                .filter { entity -> entity !is Player || player.hasLineOfSight(entity) }
                .minByOrNull { it.location.distanceSquared(point) }
            if (target != null) return target
            distance += SWING_SAMPLE_STEP
        }
        return null
    }

    private const val SWING_TARGET_DISTANCE = 4.5
    private const val SWING_SAMPLE_RADIUS = 0.55
    private const val SWING_SAMPLE_STEP = 0.15

    /** 已经触发过格挡动作的玩家，用于只在举盾的那一刻执行一次。 */
    private val blockingPlayers = hashSetOf<UUID>()

    /** 不同版本暴露的方法名不一致，解析一次后复用；都不存在时为 null 并走材质判定。 */
    private val activeItemMethod: Method? by lazy {
        sequenceOf("getActiveItem", "getItemInUse")
            .mapNotNull { name -> runCatching { Player::class.java.getMethod(name) }.getOrNull() }
            .firstOrNull()
    }

    /** 定时入口没有原生 Bukkit 事件，使用稳定单例作为脚本中的 `event` 值。 */
    private object TimerEvent : Event() {
        private val handlers = HandlerList()

        /** Bukkit Event 协议要求每种事件暴露稳定的 HandlerList，即使该事件只作为脚本上下文。 */
        override fun getHandlers(): HandlerList = handlers
    }

    /** 举盾同样来自状态轮询而非原生事件；它不可取消，脚本中的 `cancel` 对该入口无效。 */
    private object BlockingEvent : Event() {
        private val handlers = HandlerList()

        override fun getHandlers(): HandlerList = handlers
    }
}
