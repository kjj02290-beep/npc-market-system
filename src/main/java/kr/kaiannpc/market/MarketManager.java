package kr.kaiannpc.market;

import com.mojang.brigadier.arguments.IntegerArgumentType;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.saveddata.SavedData;
import net.minecraftforge.event.RegisterCommandsEvent;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.event.server.ServerStartedEvent;
import net.minecraftforge.event.server.ServerStoppingEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.ModList;
import net.minecraftforge.fml.common.Mod;
import noppes.npcs.api.NpcAPI;
import noppes.npcs.api.entity.ICustomNpc;
import noppes.npcs.api.entity.IEntity;
import noppes.npcs.api.entity.data.role.IRoleTrader;
import noppes.npcs.api.handler.ICloneHandler;
import noppes.npcs.api.item.IItemStack;

import com.mojang.brigadier.Command;
import net.minecraft.commands.Commands;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

@Mod.EventBusSubscriber(modid = NPCMarketSystem.MOD_ID)
public final class MarketManager {
    private static final int CLONE_TAB = 8;
    private static final double TARGET_RANGE = 8.0D;
    private static MinecraftServer activeServer;

    private MarketManager() {}

    @SubscribeEvent
    public static void onServerStarted(ServerStartedEvent event) {
        activeServer = event.getServer();
        if (NpcAPI.Instance() == null) {
            System.err.println("[NPC Market System] CustomNPCs API is unavailable.");
        }
    }

    @SubscribeEvent
    public static void onServerStopping(ServerStoppingEvent event) {
        activeServer = null;
    }

    @SubscribeEvent
    public static void onRegisterCommands(RegisterCommandsEvent event) {
        event.getDispatcher().register(Commands.literal("시세")
            .requires(source -> source.hasPermission(2))
            .then(Commands.literal("등록").executes(context -> registerTarget(context.getSource().getPlayerOrException())))
            .then(Commands.literal("변동")
                .then(Commands.argument("최소", IntegerArgumentType.integer(1, 10000))
                    .then(Commands.argument("최대", IntegerArgumentType.integer(1, 10000))
                        .executes(context -> setRange(
                            context.getSource().getServer(),
                            context.getSource(),
                            IntegerArgumentType.getInteger(context, "최소"),
                            IntegerArgumentType.getInteger(context, "최대"))))))
            .then(Commands.literal("변경").executes(context -> rerollAll(context.getSource().getServer(), context.getSource(), true)))
            .then(Commands.literal("화폐설정").executes(context -> setCurrencyItem(context.getSource().getPlayerOrException())))
            .then(Commands.literal("화폐초기화").executes(context -> resetCurrencyItem(context.getSource().getServer(), context.getSource())))
            .then(Commands.literal("목록").executes(context -> listEntries(context.getSource().getServer(), context.getSource())))
            .then(Commands.literal("해제").executes(context -> unregisterTarget(context.getSource().getPlayerOrException())))
        );
    }

    @SubscribeEvent
    public static void onServerTick(TickEvent.ServerTickEvent event) {
        if (event.phase != TickEvent.Phase.END) return;
        MinecraftServer server = event.getServer();
        MarketData data = MarketData.get(server);
        long now = System.currentTimeMillis();
        if (data.nextUpdateMillis == 0L) {
            data.nextUpdateMillis = nextHour(now);
            data.setDirty();
            return;
        }
        if (now >= data.nextUpdateMillis) {
            rerollAllInternal(server, data);
            data.nextUpdateMillis = nextHour(now);
            data.setDirty();
            System.out.println("[NPC Market System] Hourly market prices updated.");
        }
    }

    private static int registerTarget(ServerPlayer player) {
        NpcAPI api = NpcAPI.Instance();
        if (api == null) return fail(player, "CustomNPCs API를 찾을 수 없습니다.");
        Entity target = getLookedAtEntity(player);
        if (target == null) return fail(player, "바라보고 있는 NPC를 찾을 수 없습니다.");
        IEntity<?> wrapped = api.getIEntity(target);
        if (!(wrapped instanceof ICustomNpc<?> npc)) return fail(player, "CustomNPCs NPC가 아닙니다.");
        if (!(npc.getRole() instanceof IRoleTrader)) return fail(player, "해당 NPC의 역할이 상인이 아닙니다.");

        MarketData data = MarketData.get(player.getServer());
        for (MarketEntry existing : data.entries) {
            if (existing.templateUuid.equals(target.getUUID().toString())) {
                return fail(player, "이미 시세 관리에 등록된 NPC입니다.");
            }
        }

        String cloneName = "npc_market_" + UUID.randomUUID().toString().replace("-", "");
        ICloneHandler clones = api.getClones();
        clones.set(CLONE_TAB, cloneName, wrapped);
        double copyX = target.getX() + (Math.floorMod(target.blockPosition().getX(), 16) < 8 ? 2.0D : -2.0D);
        double copyY = target.getY();
        double copyZ = target.getZ();
        IEntity<?> spawned = clones.spawn(copyX, copyY, copyZ, CLONE_TAB, cloneName, api.getIWorld((ServerLevel) player.serverLevel()));
        if (spawned == null || spawned.getMCEntity() == null) {
            clones.remove(CLONE_TAB, cloneName);
            return fail(player, "판매용 NPC 복제에 실패했습니다. 서버 로그를 확인해주세요.");
        }
        Entity copyEntity = spawned.getMCEntity();
        copyEntity.setYRot(target.getYRot());
        copyEntity.setXRot(target.getXRot());
        IEntity<?> copyWrapped = api.getIEntity(copyEntity);
        if (!(copyWrapped instanceof ICustomNpc<?> copyNpc) || !(copyNpc.getRole() instanceof IRoleTrader)) {
            copyEntity.discard();
            clones.remove(CLONE_TAB, cloneName);
            return fail(player, "복제된 NPC의 상인 역할을 확인할 수 없습니다.");
        }

        MarketEntry entry = new MarketEntry();
        entry.templateUuid = target.getUUID().toString();
        entry.templateFingerprint = templateFingerprint(target);
        entry.copyUuid = copyEntity.getUUID().toString();
        entry.dimension = player.serverLevel().dimension().location().toString();
        entry.cloneName = cloneName;
        entry.x = copyX;
        entry.y = copyY;
        entry.z = copyZ;
        entry.yRot = target.getYRot();
        entry.xRot = target.getXRot();
        entry.minPercent = data.minPercent;
        entry.maxPercent = data.maxPercent;
        data.entries.add(entry);
        int initialPriceSlots = randomizePrices(npc, copyNpc, entry.minPercent, entry.maxPercent, data.currencyItem);
        data.setDirty();
        player.sendSystemMessage(Component.literal(
            "시세 NPC 등록 완료: 판매용 복제 NPC 생성 / 최초 가격 적용 확인 " + initialPriceSlots + "개 거래 슬롯"
        ));
        return Command.SINGLE_SUCCESS;
    }

    private static int setCurrencyItem(ServerPlayer player) {
        ItemStack held = player.getMainHandItem();
        if (held.isEmpty()) {
            return fail(player, "화폐로 사용할 아이템을 주손에 들어주세요.");
        }

        MarketData data = MarketData.get(player.getServer());
        data.currencyItem = held.copy();
        data.currencyItem.setCount(1);

        int changedSlots = rerollAllInternal(player.getServer(), data);
        data.setDirty();
        player.sendSystemMessage(Component.literal(
            "시세 화폐를 " + data.currencyItem.getHoverName().getString()
                + "로 설정했습니다. 복제 NPC에 적용 확인된 거래 슬롯: " + changedSlots
        ));
        return Command.SINGLE_SUCCESS;
    }

    private static int resetCurrencyItem(MinecraftServer server, net.minecraft.commands.CommandSourceStack source) {
        MarketData data = MarketData.get(server);
        data.currencyItem = ItemStack.EMPTY;
        int changedSlots = rerollAllInternal(server, data);
        data.setDirty();
        source.sendSuccess(() -> Component.literal(
            "시세 화폐를 기본 에메랄드로 초기화했습니다. 적용 확인된 거래 슬롯: " + changedSlots
        ), true);
        return Command.SINGLE_SUCCESS;
    }

    private static int unregisterTarget(ServerPlayer player) {
        NpcAPI api = NpcAPI.Instance();
        Entity target = getLookedAtEntity(player);
        if (target == null) return fail(player, "해제할 원본 NPC를 바라봐주세요.");
        MarketData data = MarketData.get(player.getServer());
        MarketEntry found = null;
        for (MarketEntry entry : data.entries) {
            if (entry.templateUuid.equals(target.getUUID().toString())) {
                found = entry;
                break;
            }
        }
        if (found == null) return fail(player, "바라보는 NPC는 시세 관리에 등록되어 있지 않습니다.");
        ServerLevel level = getLevel(player.server, found.dimension);
        if (level != null) {
            Entity copy = level.getEntity(UUID.fromString(found.copyUuid));
            if (copy != null) copy.discard();
        }
        if (api != null) api.getClones().remove(CLONE_TAB, found.cloneName);
        data.entries.remove(found);
        data.setDirty();
        player.sendSystemMessage(Component.literal("시세 등록을 해제하고 판매용 NPC를 제거했습니다."));
        return Command.SINGLE_SUCCESS;
    }

    private static int setRange(MinecraftServer server, net.minecraft.commands.CommandSourceStack source, int min, int max) {
        if (min > max) {
            source.sendFailure(Component.literal("최소값은 최대값보다 클 수 없습니다."));
            return 0;
        }
        MarketData data = MarketData.get(server);
        data.minPercent = min;
        data.maxPercent = max;
        for (MarketEntry entry : data.entries) {
            entry.minPercent = min;
            entry.maxPercent = max;
        }
        // Applying a new range must also reroll every registered trader immediately.
        int updated = rerollAllInternal(server, data);
        data.setDirty();
        source.sendSuccess(() -> Component.literal(
            updated > 0
                ? "시세 변동 범위 설정 및 복제 NPC 가격 적용 완료: " + min + "% ~ " + max + "% / 변경 확인된 거래 슬롯 " + updated + "개"
                : "시세 변동 범위는 저장했지만 가격 변경을 확인한 거래 슬롯이 없습니다. 원본 NPC의 기준 화폐가 에메랄드인지 확인해주세요."
        ), true);
        return Command.SINGLE_SUCCESS;
    }

    private static int rerollAll(MinecraftServer server, net.minecraft.commands.CommandSourceStack source, boolean announce) {
        MarketData data = MarketData.get(server);
        int updated = rerollAllInternal(server, data);
        data.setDirty();
        source.sendSuccess(() -> Component.literal(
            updated > 0
                ? "시세 변경 완료: 복제 NPC의 가격 변경을 " + updated + "개 거래 슬롯에서 확인했습니다. 다음 정기 갱신 시간은 유지됩니다."
                : "시세 변경 실패: 변경된 에메랄드 거래 슬롯이 없습니다. 원본 NPC의 거래 통화와 복제 NPC 등록 상태를 확인해주세요."
        ), true);
        return Command.SINGLE_SUCCESS;
    }

    private static int rerollAllInternal(MinecraftServer server, MarketData data) {
        NpcAPI api = NpcAPI.Instance();
        if (api == null) return 0;
        int updated = 0;
        for (MarketEntry entry : data.entries) {
            ServerLevel level = getLevel(server, entry.dimension);
            if (level == null) continue;
            Entity originalEntity = level.getEntity(UUID.fromString(entry.templateUuid));
            if (originalEntity == null) continue;
            IEntity<?> originalWrapped = api.getIEntity(originalEntity);
            if (!(originalWrapped instanceof ICustomNpc<?> originalNpc) || !(originalNpc.getRole() instanceof IRoleTrader)) continue;

            Entity oldCopy = level.getEntity(UUID.fromString(entry.copyUuid));
            if (oldCopy == null && !level.hasChunkAt(BlockPos.containing(entry.x, entry.y, entry.z))) continue;
            double x = oldCopy != null ? oldCopy.getX() : entry.x;
            double y = oldCopy != null ? oldCopy.getY() : entry.y;
            double z = oldCopy != null ? oldCopy.getZ() : entry.z;
            float yaw = oldCopy != null ? oldCopy.getYRot() : entry.yRot;
            float pitch = oldCopy != null ? oldCopy.getXRot() : entry.xRot;

            Entity activeCopy = oldCopy;
            String fingerprint = templateFingerprint(originalEntity);
            boolean refreshClone = oldCopy == null || !Objects.equals(entry.templateFingerprint, fingerprint);
            if (refreshClone) {
                ICloneHandler clones = api.getClones();
                clones.set(CLONE_TAB, entry.cloneName, originalWrapped);
                IEntity<?> spawned = clones.spawn(x, y, z, CLONE_TAB, entry.cloneName, api.getIWorld(level));
                if (spawned == null || spawned.getMCEntity() == null) continue;
                Entity refreshedEntity = spawned.getMCEntity();
                refreshedEntity.setYRot(yaw);
                refreshedEntity.setXRot(pitch);
                if (oldCopy != null && oldCopy != refreshedEntity) oldCopy.discard();
                activeCopy = refreshedEntity;
                entry.copyUuid = refreshedEntity.getUUID().toString();
                entry.templateFingerprint = fingerprint;
            }

            IEntity<?> activeWrapped = api.getIEntity(activeCopy);
            if (!(activeWrapped instanceof ICustomNpc<?> activeNpc) || !(activeNpc.getRole() instanceof IRoleTrader)) continue;
            int verifiedSlots = randomizePrices(originalNpc, activeNpc, entry.minPercent, entry.maxPercent, data.currencyItem);
            updated += verifiedSlots;
            entry.x = x;
            entry.y = y;
            entry.z = z;
            entry.yRot = yaw;
            entry.xRot = pitch;
        }
        data.setDirty();
        return updated;
    }

    /**
     * The original emerald count is used as the base price. The configured currency item
     * replaces emerald only in the cloned NPC's trader inventory.
     */
    private static int randomizePrices(
            ICustomNpc<?> sourceNpc,
            ICustomNpc<?> copyNpc,
            int min,
            int max,
            ItemStack configuredCurrency) {
        if (!(sourceNpc.getRole() instanceof IRoleTrader sourceRole)
                || !(copyNpc.getRole() instanceof noppes.npcs.roles.RoleTrader copyRole)) {
            return 0;
        }

        int changedSlots = 0;
        boolean useConfiguredCurrency = configuredCurrency != null && !configuredCurrency.isEmpty();

        for (int slot = 0; slot < 18; slot++) {
            IItemStack sold = sourceRole.getSold(slot);
            if (sold == null || sold.isEmpty()) continue;

            IItemStack baseCurrency1 = sourceRole.getCurrency1(slot);
            IItemStack baseCurrency2 = sourceRole.getCurrency2(slot);

            if (isEmerald(baseCurrency1)) {
                IItemStack previousCurrency = copyRole.getCurrency1(slot);
                ItemStack targetTemplate = useConfiguredCurrency
                    ? configuredCurrency.copy()
                    : baseCurrency1.getMCItemStack().copy();
                int previousAmount = isSameCurrency(previousCurrency, targetTemplate)
                    ? previousCurrency.getStackSize() : -1;

                ItemStack priceStack = createPriceStack(baseCurrency1, targetTemplate, min, max, previousAmount);
                copyRole.inventoryCurrency.setItem(slot, priceStack.copy());

                ItemStack written = copyRole.inventoryCurrency.getItem(slot);
                if (ItemStack.isSameItemSameTags(written, priceStack)
                        && written.getCount() == priceStack.getCount()) {
                    changedSlots++;
                } else {
                    System.err.println("[NPC Market System] Failed to verify clone currency slot " + slot);
                }
            }

            if (isEmerald(baseCurrency2)) {
                IItemStack previousCurrency = copyRole.getCurrency2(slot);
                ItemStack targetTemplate = useConfiguredCurrency
                    ? configuredCurrency.copy()
                    : baseCurrency2.getMCItemStack().copy();
                int previousAmount = isSameCurrency(previousCurrency, targetTemplate)
                    ? previousCurrency.getStackSize() : -1;

                ItemStack priceStack = createPriceStack(baseCurrency2, targetTemplate, min, max, previousAmount);
                copyRole.inventoryCurrency.setItem(slot + 18, priceStack.copy());

                ItemStack written = copyRole.inventoryCurrency.getItem(slot + 18);
                if (ItemStack.isSameItemSameTags(written, priceStack)
                        && written.getCount() == priceStack.getCount()) {
                    changedSlots++;
                } else {
                    System.err.println("[NPC Market System] Failed to verify second clone currency slot " + slot);
                }
            }
        }

        copyRole.inventoryCurrency.setChanged();
        copyRole.toSave = true;
        copyNpc.updateClient();
        return changedSlots;
    }

    private static boolean isSameCurrency(IItemStack current, ItemStack expected) {
        return current != null && !current.isEmpty()
            && current.getMCItemStack() != null
            && ItemStack.isSameItemSameTags(current.getMCItemStack(), expected);
    }

    private static ItemStack createPriceStack(
            IItemStack baseCurrency,
            ItemStack targetTemplate,
            int min,
            int max,
            int previousAmount) {
        ItemStack result = targetTemplate.copy();
        int percent = ThreadLocalRandom.current().nextInt(min, max + 1);
        int quantity = scaledQuantity(baseCurrency.getStackSize(), result.getMaxStackSize(), percent);

        List<Integer> alternatives = new ArrayList<>();
        for (int candidatePercent = min; candidatePercent <= max; candidatePercent++) {
            int candidateQuantity = scaledQuantity(baseCurrency.getStackSize(), result.getMaxStackSize(), candidatePercent);
            if (candidateQuantity != previousAmount && !alternatives.contains(candidateQuantity)) {
                alternatives.add(candidateQuantity);
            }
        }
        if (quantity == previousAmount && !alternatives.isEmpty()) {
            quantity = alternatives.get(ThreadLocalRandom.current().nextInt(alternatives.size()));
        }

        result.setCount(quantity);
        return result;
    }

    private static int scaledQuantity(int baseAmount, int maxStackSize, int percent) {
        long quantity = Math.round(baseAmount * (percent / 100.0D));
        return (int) Math.max(1L, Math.min((long) maxStackSize, quantity));
    }

    private static boolean isEmerald(IItemStack stack) {
        return stack != null && !stack.isEmpty()
            && stack.getMCItemStack() != null
            && stack.getMCItemStack().is(net.minecraft.world.item.Items.EMERALD);
    }

    private static int listEntries(MinecraftServer server, net.minecraft.commands.CommandSourceStack source) {
        MarketData data = MarketData.get(server);
        String currencyName = data.currencyItem.isEmpty() ? "에메랄드(기본)" : data.currencyItem.getHoverName().getString();
        source.sendSuccess(() -> Component.literal(
            "등록된 시세 NPC: " + data.entries.size() + "개 / 변동 범위: "
                + data.minPercent + "% ~ " + data.maxPercent + "% / 가격 화폐: " + currencyName
        ), false);
        for (int i = 0; i < data.entries.size(); i++) {
            MarketEntry entry = data.entries.get(i);
            String message = (i + 1) + ". 원본 UUID " + entry.templateUuid + " | 판매 NPC 위치 " +
                entry.dimension + " " + String.format("%.1f, %.1f, %.1f", entry.x, entry.y, entry.z) +
                " | " + entry.minPercent + "%~" + entry.maxPercent + "%";
            source.sendSuccess(() -> Component.literal(message), false);
            ServerLevel level = getLevel(server, entry.dimension);
            if (level != null) {
                Entity copyEntity = level.getEntity(UUID.fromString(entry.copyUuid));
                if (copyEntity != null && NpcAPI.Instance() != null) {
                    IEntity<?> wrapped = NpcAPI.Instance().getIEntity(copyEntity);
                    if (wrapped instanceof ICustomNpc<?> copyNpc && copyNpc.getRole() instanceof IRoleTrader trader) {
                        for (int slot = 0; slot < 18; slot++) {
                            IItemStack sold = trader.getSold(slot);
                            IItemStack currency1 = trader.getCurrency1(slot);
                            IItemStack currency2 = trader.getCurrency2(slot);
                            if (sold == null || sold.isEmpty()) continue;
                            String price = (currency1 == null || currency1.isEmpty() ? "" : currency1.getStackSize() + "x " + currency1.getDisplayName());
                            if (currency2 != null && !currency2.isEmpty()) price += (price.isEmpty() ? "" : " + ") + currency2.getStackSize() + "x " + currency2.getDisplayName();
                            String tradeLine = "   - " + sold.getDisplayName() + " ← " + (price.isEmpty() ? "가격 정보 없음" : price);
                            source.sendSuccess(() -> Component.literal(tradeLine), false);
                        }
                    }
                }
            }
        }
        long next = data.nextUpdateMillis;
        String time = next == 0 ? "서버 시작 후 설정" : new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new java.util.Date(next));
        source.sendSuccess(() -> Component.literal("다음 자동 시세 갱신: " + time), false);
        return Command.SINGLE_SUCCESS;
    }

    private static Entity getLookedAtEntity(ServerPlayer player) {
        NpcAPI api = NpcAPI.Instance();
        if (api == null) return null;

        Vec3 start = player.getEyePosition();
        Vec3 end = start.add(player.getLookAngle().scale(TARGET_RANGE));
        Entity nearestNpc = null;
        Vec3 nearestHit = null;
        double nearestDistance = TARGET_RANGE * TARGET_RANGE;

        // Search nearby entities directly instead of relying on Entity.pick(),
        // which may not select CustomNPC entities consistently on the server.
        for (Entity candidate : player.level().getEntities(
                player, player.getBoundingBox().inflate(TARGET_RANGE),
                entity -> entity != player && !entity.isSpectator())) {
            IEntity<?> wrapped;
            try {
                wrapped = api.getIEntity(candidate);
            } catch (RuntimeException ignored) {
                continue;
            }
            if (!(wrapped instanceof ICustomNpc<?>)) continue;

            var intersection = candidate.getBoundingBox().inflate(0.15D).clip(start, end);
            if (intersection.isEmpty()) continue;

            Vec3 hit = intersection.get();
            double distance = start.distanceToSqr(hit);
            if (distance < nearestDistance) {
                nearestDistance = distance;
                nearestNpc = candidate;
                nearestHit = hit;
            }
        }

        if (nearestNpc == null || nearestHit == null) return null;

        // Do not select an NPC hidden behind a solid block.
        HitResult blockHit = player.level().clip(new ClipContext(
                start, end, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, player));
        if (blockHit.getType() != HitResult.Type.MISS
                && start.distanceToSqr(blockHit.getLocation()) + 1.0E-4D < nearestDistance) {
            return null;
        }
        return nearestNpc;
    }

    private static ServerLevel getLevel(MinecraftServer server, String dimension) {
        try {
            return server.getLevel(ResourceKey.create(Registries.DIMENSION, new ResourceLocation(dimension)));
        } catch (Exception ignored) {
            return null;
        }
    }

    private static String templateFingerprint(Entity entity) {
        CompoundTag snapshot = entity.saveWithoutId(new CompoundTag());
        snapshot.remove("Pos");
        snapshot.remove("Motion");
        snapshot.remove("Rotation");
        snapshot.remove("Health");
        snapshot.remove("Air");
        snapshot.remove("FallDistance");
        snapshot.remove("Fire");
        snapshot.remove("OnGround");
        snapshot.remove("PortalCooldown");
        snapshot.remove("HurtTime");
        snapshot.remove("DeathTime");
        snapshot.remove("HurtByTimestamp");
        return snapshot.toString();
    }

    private static long nextHour(long now) {
        long hour = 60L * 60L * 1000L;
        return (Math.floorDiv(now, hour) + 1L) * hour;
    }

    private static int fail(ServerPlayer player, String message) {
        player.sendSystemMessage(Component.literal(message));
        return 0;
    }

    private static final class MarketEntry {
        String templateUuid;
        String copyUuid;
        String templateFingerprint;
        String dimension;
        String cloneName;
        double x, y, z;
        float yRot, xRot;
        int minPercent, maxPercent;

        CompoundTag save() {
            CompoundTag tag = new CompoundTag();
            tag.putString("Template", templateUuid);
            tag.putString("Copy", copyUuid);
            tag.putString("TemplateFingerprint", templateFingerprint == null ? "" : templateFingerprint);
            tag.putString("Dimension", dimension);
            tag.putString("CloneName", cloneName);
            tag.putDouble("X", x); tag.putDouble("Y", y); tag.putDouble("Z", z);
            tag.putFloat("Yaw", yRot); tag.putFloat("Pitch", xRot);
            tag.putInt("Min", minPercent); tag.putInt("Max", maxPercent);
            return tag;
        }

        static MarketEntry load(CompoundTag tag) {
            MarketEntry entry = new MarketEntry();
            entry.templateUuid = tag.getString("Template");
            entry.copyUuid = tag.getString("Copy");
            entry.templateFingerprint = tag.getString("TemplateFingerprint");
            entry.dimension = tag.getString("Dimension");
            entry.cloneName = tag.getString("CloneName");
            entry.x = tag.getDouble("X"); entry.y = tag.getDouble("Y"); entry.z = tag.getDouble("Z");
            entry.yRot = tag.getFloat("Yaw"); entry.xRot = tag.getFloat("Pitch");
            entry.minPercent = tag.getInt("Min"); entry.maxPercent = tag.getInt("Max");
            return entry;
        }
    }

    private static final class MarketData extends SavedData {
        final List<MarketEntry> entries = new ArrayList<>();
        int minPercent = 80;
        int maxPercent = 120;
        long nextUpdateMillis;
        ItemStack currencyItem = ItemStack.EMPTY;

        static MarketData get(MinecraftServer server) {
            return server.overworld().getDataStorage().computeIfAbsent(MarketData::load, MarketData::new, "npc_market_system");
        }

        static MarketData load(CompoundTag tag) {
            MarketData data = new MarketData();
            data.minPercent = tag.contains("Min") ? tag.getInt("Min") : 80;
            data.maxPercent = tag.contains("Max") ? tag.getInt("Max") : 120;
            data.nextUpdateMillis = tag.getLong("NextUpdate");
            data.currencyItem = tag.contains("CurrencyItem", Tag.TAG_COMPOUND)
                ? ItemStack.of(tag.getCompound("CurrencyItem")) : ItemStack.EMPTY;
            ListTag list = tag.getList("Entries", Tag.TAG_COMPOUND);
            for (int i = 0; i < list.size(); i++) data.entries.add(MarketEntry.load(list.getCompound(i)));
            return data;
        }

        @Override
        public CompoundTag save(CompoundTag tag) {
            tag.putInt("Min", minPercent);
            tag.putInt("Max", maxPercent);
            tag.putLong("NextUpdate", nextUpdateMillis);
            if (!currencyItem.isEmpty()) {
                ItemStack savedCurrency = currencyItem.copy();
                savedCurrency.setCount(1);
                tag.put("CurrencyItem", savedCurrency.save(new CompoundTag()));
            } else {
                tag.remove("CurrencyItem");
            }
            ListTag list = new ListTag();
            for (MarketEntry entry : entries) list.add(entry.save());
            tag.put("Entries", list);
            return tag;
        }
    }
}
