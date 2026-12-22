package com.general000.griddeck.ext.quest.bridge;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.CompressedStreamTools;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.StatCollector;
import net.minecraftforge.fluids.Fluid;
import net.minecraftforge.fluids.FluidRegistry;
import net.minecraftforge.fluids.FluidStack;
import net.minecraftforge.oredict.OreDictionary;

import org.apache.logging.log4j.Logger;

import com.general000.griddeck.core.spi.AssetRegistry;
import com.general000.griddeck.ext.quest.model.QuestDetail;
import com.general000.griddeck.ext.quest.model.QuestExternalPrereq;
import com.general000.griddeck.ext.quest.model.QuestGraphData;
import com.general000.griddeck.ext.quest.model.QuestGraphEdge;
import com.general000.griddeck.ext.quest.model.QuestGraphNode;
import com.general000.griddeck.ext.quest.model.QuestItemRequirement;
import com.general000.griddeck.ext.quest.model.QuestLineSummary;
import com.general000.griddeck.ext.quest.model.QuestRewardDto;
import com.general000.griddeck.ext.quest.model.QuestSubmitInput;
import com.general000.griddeck.ext.quest.model.QuestTaskApplyResult;
import com.general000.griddeck.ext.quest.model.QuestTaskDto;
import com.mojang.authlib.GameProfile;

import cpw.mods.fml.common.registry.GameRegistry;

/**
 * Pure-reflection BetterQuesting 3.8.92 (vanilla GTNH 2.9.0) bridge.
 * <p>
 * Zero compile-time imports of {@code betterquesting.*} or {@code bq_standard.*};
 * zero implicit chunk loading; all mutating and database reads execute on the server main thread.
 */
public final class BqReflectBridge implements QuestBridge {

    private static final Pattern MC_COLOR_ALL = Pattern.compile("\u00A7[0-9a-fA-Fk-oK-OrR]");
    private static final Pattern MC_COLOR_FIRST = Pattern.compile("\u00A7[0-9a-fA-F]");

    private static final class IdValueEntry {
        final int id;
        final Object value;

        IdValueEntry(int id, Object value) {
            this.id = id;
            this.value = value;
        }
    }

    private static final class LineRef {
        final String lineId;
        final String lineName;

        LineRef(String lineId, String lineName) {
            this.lineId = lineId;
            this.lineName = lineName;
        }
    }

    private final BqApiProbe probe;
    private final AssetRegistry assets;
    private final Logger log;

    public BqReflectBridge(BqApiProbe probe, AssetRegistry assets, Logger log) {
        this.probe = probe;
        this.assets = assets;
        this.log = log;
    }

    @Override
    public boolean isAvailable() {
        return probe != null && probe.available;
    }

    @Override
    public String unavailableReason() {
        return probe == null ? "BetterQuesting 探针未初始化" : probe.failureReason;
    }

    @Override
    public String resolvePlayerUuid(String playerName) {
        UUID u = resolvePlayerUuidInternal(playerName);
        return u != null ? u.toString() : null;
    }

    @Override
    public List<QuestLineSummary> listQuestLinesOnMainThread(String playerName) {
        if (!isAvailable()) {
            return Collections.emptyList();
        }
        UUID playerUuid = resolvePlayerUuidInternal(playerName);
        List<Map.Entry<UUID, Object>> ordered = getOrderedQuestLines();
        List<QuestLineSummary> out = new ArrayList<QuestLineSummary>(ordered.size());

        int idx = 0;
        for (Map.Entry<UUID, Object> entry : ordered) {
            UUID lineUuid = entry.getKey();
            Object line = entry.getValue();
            if (lineUuid == null || line == null) continue;

            QuestLineSummary sum = new QuestLineSummary();
            sum.lineId = lineUuid.toString();
            sum.order = idx++;

            String rawName = readQuestLineName(line, sum.lineId);
            String translatedName = translateText(rawName);
            sum.colorCode = extractFirstColorCode(translatedName);
            sum.name = stripColorCodes(translatedName);
            if (sum.name.isEmpty()) sum.name = sum.lineId;

            String rawDesc = readQuestLineDesc(line);
            sum.description = stripColorCodes(translateText(rawDesc));
            sum.iconKey = readIconKeyFromProperty(line, probe.mLineGetProperty);

            int total = 0;
            int completed = 0;
            int unclaimed = 0;
            List<Map.Entry<UUID, Object>> lineEntries = getQuestLineEntries(line);
            for (Map.Entry<UUID, Object> qe : lineEntries) {
                UUID qUuid = qe.getKey();
                Object quest = getQuestByUuid(qUuid);
                if (quest == null) continue;
                total++;
                String st = computeQuestState(quest, playerUuid);
                if (QuestGraphNode.STATE_COMPLETED.equals(st) || QuestGraphNode.STATE_UNCLAIMED.equals(st)) {
                    completed++;
                }
                if (QuestGraphNode.STATE_UNCLAIMED.equals(st)) {
                    unclaimed++;
                }
            }
            sum.totalCount = total;
            sum.completedCount = completed;
            sum.unclaimedCount = unclaimed;
            out.add(sum);
        }
        return out;
    }

    @Override
    public QuestGraphData getQuestLineGraphOnMainThread(String lineId, String playerName) {
        if (!isAvailable() || lineId == null || lineId.trim().isEmpty()) {
            return null;
        }
        UUID lineUuid = parseUuid(lineId);
        Object line = findQuestLine(lineUuid, lineId.trim());
        if (line == null) {
            return null;
        }
        UUID playerUuid = resolvePlayerUuidInternal(playerName);
        Map<UUID, LineRef> questToLine = buildQuestToLineIndex();

        QuestGraphData data = new QuestGraphData();
        data.lineId = lineUuid != null ? lineUuid.toString() : lineId.trim();
        String translatedName = translateText(readQuestLineName(line, data.lineId));
        data.colorCode = extractFirstColorCode(translatedName);
        data.name = stripColorCodes(translatedName);
        if (data.name.isEmpty()) data.name = data.lineId;
        data.description = stripColorCodes(translateText(readQuestLineDesc(line)));

        List<Map.Entry<UUID, Object>> entries = getQuestLineEntries(line);
        Set<UUID> inLineIds = new LinkedHashSet<UUID>();
        for (Map.Entry<UUID, Object> e : entries) {
            if (e.getKey() != null && getQuestByUuid(e.getKey()) != null) {
                inLineIds.add(e.getKey());
            }
        }

        int total = 0;
        int completed = 0;
        int unclaimed = 0;

        for (Map.Entry<UUID, Object> e : entries) {
            UUID qUuid = e.getKey();
            Object lineEntry = e.getValue();
            Object quest = getQuestByUuid(qUuid);
            if (qUuid == null || lineEntry == null || quest == null) continue;

            QuestGraphNode node = new QuestGraphNode();
            node.questId = qUuid.toString();
            node.x = invokeInt(probe.mLineEntryPosX, lineEntry, 0);
            node.y = invokeInt(probe.mLineEntryPosY, lineEntry, 0);
            node.sizeX = Math.max(1, invokeInt(probe.mLineEntrySizeX, lineEntry, 24));
            node.sizeY = Math.max(1, invokeInt(probe.mLineEntrySizeY, lineEntry, 24));

            String qRawName = readQuestStringProp(quest, probe.propName, node.questId);
            String qTranslated = translateText(qRawName);
            node.colorCode = extractFirstColorCode(qTranslated);
            node.name = stripColorCodes(qTranslated);
            if (node.name.isEmpty()) node.name = node.questId;

            node.isMain = readQuestBoolProp(quest, probe.propMain, false);
            node.iconKey = readIconKeyFromProperty(quest, probe.mQuestGetProperty);
            node.state = computeQuestState(quest, playerUuid);

            total++;
            if (QuestGraphNode.STATE_COMPLETED.equals(node.state)
                || QuestGraphNode.STATE_UNCLAIMED.equals(node.state)) {
                completed++;
            }
            if (QuestGraphNode.STATE_UNCLAIMED.equals(node.state)) {
                unclaimed++;
            }

            List<UUID> reqs = readQuestRequirements(quest);
            for (UUID reqUuid : reqs) {
                if (reqUuid == null) continue;
                String reqIdStr = reqUuid.toString();
                node.prereqs.add(reqIdStr);
                boolean isExternal = !inLineIds.contains(reqUuid);
                data.edges.add(new QuestGraphEdge(reqIdStr, node.questId, isExternal));
                if (isExternal) {
                    node.externalPrereqs.add(buildExternalPrereq(reqUuid, playerUuid, questToLine));
                }
            }
            data.nodes.add(node);
        }

        data.totalCount = total;
        data.completedCount = completed;
        data.unclaimedCount = unclaimed;
        return data;
    }

    @Override
    public QuestDetail getQuestDetailOnMainThread(String questId, String playerName) {
        if (!isAvailable() || questId == null || questId.trim().isEmpty()) {
            return null;
        }
        UUID questUuid = parseUuid(questId);
        if (questUuid == null) {
            return null;
        }
        Object quest = getQuestByUuid(questUuid);
        if (quest == null) {
            return null;
        }
        UUID playerUuid = resolvePlayerUuidInternal(playerName);
        Map<UUID, LineRef> questToLine = buildQuestToLineIndex();

        QuestDetail detail = new QuestDetail();
        detail.questId = questUuid.toString();

        String qTranslatedName = translateText(readQuestStringProp(quest, probe.propName, detail.questId));
        detail.colorCode = extractFirstColorCode(qTranslatedName);
        detail.name = stripColorCodes(qTranslatedName);
        if (detail.name.isEmpty()) detail.name = detail.questId;

        String qTranslatedDesc = translateText(readQuestStringProp(quest, probe.propDesc, ""));
        detail.description = stripColorCodes(qTranslatedDesc);

        detail.isMain = readQuestBoolProp(quest, probe.propMain, false);
        detail.iconKey = readIconKeyFromProperty(quest, probe.mQuestGetProperty);
        detail.state = computeQuestState(quest, playerUuid);
        detail.taskLogic = readQuestLogicProp(quest, probe.propLogicTask, "AND");
        detail.questLogic = readQuestLogicProp(quest, probe.propLogicQuest, "AND");
        detail.repeatable = readQuestIntProp(quest, probe.propRepeatTime, -1) >= 0;

        // Prerequisites
        List<UUID> reqs = readQuestRequirements(quest);
        for (UUID reqUuid : reqs) {
            if (reqUuid == null) continue;
            detail.prereqs.add(reqUuid.toString());
            detail.prereqDetails.add(buildExternalPrereq(reqUuid, playerUuid, questToLine));
        }

        // Tasks
        List<IdValueEntry> taskEntries = getDbEntries(invokeNoArg(probe.mQuestGetTasks, quest));
        boolean hasSubmittableTask = false;
        for (int i = 0; i < taskEntries.size(); i++) {
            IdValueEntry te = taskEntries.get(i);
            if (te.value == null) continue;
            QuestTaskDto dto = buildTaskDto(i, te.id, te.value, playerUuid);
            if (dto.submittable && !dto.completed) {
                hasSubmittableTask = true;
            }
            detail.tasks.add(dto);
        }
        detail.canSubmit = QuestGraphNode.STATE_UNLOCKED.equals(detail.state) && hasSubmittableTask;

        // Rewards
        List<IdValueEntry> rewardEntries = getDbEntries(invokeNoArg(probe.mQuestGetRewards, quest));
        boolean allRewardsClaimable = !rewardEntries.isEmpty();
        String blockReason = "";
        for (int i = 0; i < rewardEntries.size(); i++) {
            IdValueEntry re = rewardEntries.get(i);
            if (re.value == null) continue;
            QuestRewardDto dto = buildRewardDto(i, re.id, re.value);
            if (!dto.aeClaimable) {
                allRewardsClaimable = false;
                if (blockReason.isEmpty()) {
                    blockReason = QuestRewardDto.TYPE_OTHER.equals(dto.type)
                        ? ("包含非物品奖励 (" + dto.className + ")，请在游戏内领取")
                        : "奖励包含无法解析的物品条目，请在游戏内领取";
                }
            }
            detail.rewards.add(dto);
        }
        if (QuestGraphNode.STATE_UNCLAIMED.equals(detail.state)) {
            detail.canClaimToAe = allRewardsClaimable;
            detail.claimBlockReason = allRewardsClaimable ? "" : blockReason;
        } else {
            detail.canClaimToAe = false;
            detail.claimBlockReason = "";
        }

        return detail;
    }

    @Override
    public QuestTaskApplyResult markCheckboxCompleteOnMainThread(String questId, int taskIndex, String playerName) {
        if (!isAvailable()) {
            return QuestTaskApplyResult.failure(unavailableReason());
        }
        UUID questUuid = parseUuid(questId);
        UUID playerUuid = resolvePlayerUuidInternal(playerName);
        if (questUuid == null || playerUuid == null) {
            return QuestTaskApplyResult.failure("无效的任务 ID 或玩家名");
        }
        Object quest = getQuestByUuid(questUuid);
        if (quest == null) {
            return QuestTaskApplyResult.failure("未找到指定任务: " + questId);
        }
        if (invokeBool(probe.mQuestIsComplete, quest, false, playerUuid)) {
            QuestTaskApplyResult already = new QuestTaskApplyResult();
            already.ok = true;
            already.taskCompleted = true;
            already.questCompleted = true;
            already.newQuestState = computeQuestState(quest, playerUuid);
            already.message = "任务已完成";
            return already;
        }
        if (!invokeBool(probe.mQuestIsUnlocked, quest, false, playerUuid)) {
            return QuestTaskApplyResult.failure("任务尚未解锁");
        }
        List<IdValueEntry> taskEntries = getDbEntries(invokeNoArg(probe.mQuestGetTasks, quest));
        if (taskIndex < 0 || taskIndex >= taskEntries.size()) {
            return QuestTaskApplyResult.failure("任务子项索引越界: " + taskIndex);
        }
        Object task = taskEntries.get(taskIndex).value;
        if (task == null || probe.cTaskCheckbox == null || !probe.cTaskCheckbox.isInstance(task)) {
            return QuestTaskApplyResult.failure("目标子项不是复选框任务");
        }
        try {
            if (probe.mCheckboxSetComplete != null) {
                probe.mCheckboxSetComplete.invoke(task, playerUuid);
            } else {
                Method mSet = BqApiProbe.findMethod(task.getClass(), "setComplete", UUID.class);
                if (mSet == null) {
                    return QuestTaskApplyResult.failure("无法反射调用 TaskCheckbox.setComplete");
                }
                mSet.invoke(task, playerUuid);
            }
            boolean questCompleted = checkAndCompleteQuest(questUuid, quest, playerUuid);
            syncPartyAndPlayer(playerUuid, questUuid);

            QuestTaskApplyResult res = new QuestTaskApplyResult();
            res.ok = true;
            res.taskCompleted = isTaskComplete(task, playerUuid);
            res.questCompleted = questCompleted || invokeBool(probe.mQuestIsComplete, quest, false, playerUuid);
            res.newQuestState = computeQuestState(quest, playerUuid);
            res.message = "已勾选完成复选框任务";
            return res;
        } catch (Throwable t) {
            log.warn("[ext.quest] markCheckboxComplete failed for quest={}", questId, t);
            return QuestTaskApplyResult.failure("复选框提交失败: " + t.getMessage());
        }
    }

    @Override
    public QuestTaskApplyResult markDetectTaskCompleteOnMainThread(String questId, int taskIndex, String playerName) {
        if (!isAvailable()) {
            return QuestTaskApplyResult.failure(unavailableReason());
        }
        UUID questUuid = parseUuid(questId);
        UUID playerUuid = resolvePlayerUuidInternal(playerName);
        if (questUuid == null || playerUuid == null) {
            return QuestTaskApplyResult.failure("无效的任务 ID 或玩家名");
        }
        Object quest = getQuestByUuid(questUuid);
        if (quest == null) {
            return QuestTaskApplyResult.failure("未找到指定任务: " + questId);
        }
        if (!invokeBool(probe.mQuestIsUnlocked, quest, false, playerUuid)) {
            return QuestTaskApplyResult.failure("任务尚未解锁");
        }
        List<IdValueEntry> taskEntries = getDbEntries(invokeNoArg(probe.mQuestGetTasks, quest));
        if (taskIndex < 0 || taskIndex >= taskEntries.size()) {
            return QuestTaskApplyResult.failure("任务子项索引越界: " + taskIndex);
        }
        Object task = taskEntries.get(taskIndex).value;
        if (task == null) {
            return QuestTaskApplyResult.failure("任务子项不存在");
        }

        try {
            if (probe.cTaskRetrieval != null && probe.cTaskRetrieval.isInstance(task)) {
                boolean consume = readBoolField(probe.fRetrievalConsume, task, false);
                if (consume) {
                    return QuestTaskApplyResult.failure("该任务为消耗型任务，不允许仅检测完成");
                }
                List<?> reqList = readListField(probe.fRetrievalRequiredItems, task);
                int[] fullProg = new int[reqList.size()];
                for (int i = 0; i < reqList.size(); i++) {
                    fullProg[i] = Math.max(1, readBigStackCount(reqList.get(i)));
                }
                if (probe.mRetrievalSetProgress != null) {
                    probe.mRetrievalSetProgress.invoke(task, playerUuid, fullProg);
                }
                if (probe.mRetrievalSetComplete != null) {
                    probe.mRetrievalSetComplete.invoke(task, playerUuid);
                }
            } else if (probe.cTaskFluid != null && probe.cTaskFluid.isInstance(task)) {
                boolean consume = readBoolField(probe.fFluidConsume, task, false);
                if (consume) {
                    return QuestTaskApplyResult.failure("该流体任务为消耗型任务，不允许仅检测完成");
                }
                List<?> reqList = readListField(probe.fFluidRequiredFluids, task);
                int[] fullProg = new int[reqList.size()];
                for (int i = 0; i < reqList.size(); i++) {
                    Object o = reqList.get(i);
                    fullProg[i] = (o instanceof FluidStack) ? Math.max(1, ((FluidStack) o).amount) : 1;
                }
                if (probe.mFluidSetProgress != null) {
                    probe.mFluidSetProgress.invoke(task, playerUuid, fullProg);
                }
                if (probe.mFluidSetComplete != null) {
                    probe.mFluidSetComplete.invoke(task, playerUuid);
                }
            } else {
                return QuestTaskApplyResult.failure("目标子项不是可检测的物品/流体任务");
            }

            boolean questCompleted = checkAndCompleteQuest(questUuid, quest, playerUuid);
            syncPartyAndPlayer(playerUuid, questUuid);

            QuestTaskApplyResult res = new QuestTaskApplyResult();
            res.ok = true;
            res.taskCompleted = isTaskComplete(task, playerUuid);
            res.questCompleted = questCompleted || invokeBool(probe.mQuestIsComplete, quest, false, playerUuid);
            res.newQuestState = computeQuestState(quest, playerUuid);
            res.message = "AE 库存校验通过，已标记检测任务完成（未消耗物品）";
            return res;
        } catch (Throwable t) {
            log.warn("[ext.quest] markDetectTaskComplete failed for quest={}", questId, t);
            return QuestTaskApplyResult.failure("检测任务完成失败: " + t.getMessage());
        }
    }

    @Override
    public QuestTaskApplyResult submitTaskOnMainThread(String questId, int taskIndex, List<QuestSubmitInput> inputs,
        String playerName) {
        QuestTaskApplyResult res = new QuestTaskApplyResult();
        // Fail-safe escrow default: mark 100% of inputs as unconsumed until BQ explicitly accepts them!
        if (inputs != null) {
            for (QuestSubmitInput in : inputs) {
                if (in != null && in.count > 0L) {
                    res.consumedByReqIndex.put(Integer.valueOf(in.requirementIndex), Long.valueOf(0L));
                    res.unconsumedByReqIndex.put(Integer.valueOf(in.requirementIndex), Long.valueOf(in.count));
                }
            }
        }

        if (!isAvailable()) {
            res.ok = false;
            res.message = unavailableReason();
            return res;
        }
        UUID questUuid = parseUuid(questId);
        UUID playerUuid = resolvePlayerUuidInternal(playerName);
        if (questUuid == null || playerUuid == null) {
            res.ok = false;
            res.message = "无效的任务 ID 或玩家名";
            return res;
        }
        Object quest = getQuestByUuid(questUuid);
        if (quest == null) {
            res.ok = false;
            res.message = "未找到指定任务: " + questId;
            return res;
        }
        if (!invokeBool(probe.mQuestIsUnlocked, quest, false, playerUuid)) {
            res.ok = false;
            res.message = "任务尚未解锁";
            return res;
        }
        if (invokeBool(probe.mQuestIsComplete, quest, false, playerUuid)) {
            res.ok = false;
            res.message = "任务已完成，无法重复提交";
            return res;
        }

        List<IdValueEntry> taskEntries = getDbEntries(invokeNoArg(probe.mQuestGetTasks, quest));
        if (taskIndex < 0 || taskIndex >= taskEntries.size()) {
            res.ok = false;
            res.message = "任务子项索引越界: " + taskIndex;
            return res;
        }
        Object task = taskEntries.get(taskIndex).value;
        if (task == null) {
            res.ok = false;
            res.message = "任务子项不存在";
            return res;
        }
        if (isTaskComplete(task, playerUuid)) {
            res.ok = false;
            res.message = "该任务子项已完成";
            return res;
        }

        Map.Entry<UUID, Object> questEntry = new AbstractMap.SimpleImmutableEntry<UUID, Object>(questUuid, quest);
        boolean anyConsumed = false;

        try {
            if (probe.cTaskRetrieval != null && probe.cTaskRetrieval.isInstance(task)) {
                if (probe.mRetrievalSubmitItem == null) {
                    res.ok = false;
                    res.message = "TaskRetrieval.submitItem 反射方法不可用";
                    return res;
                }
                List<?> reqItems = readListField(probe.fRetrievalRequiredItems, task);
                if (inputs != null) {
                    for (QuestSubmitInput in : inputs) {
                        if (in == null || in.count <= 0L) continue;
                        ItemStack template = reconstructItemStack(in, reqItems);
                        if (template == null) continue;

                        long remainingToFeed = in.count;
                        long totalConsumed = 0L;
                        while (remainingToFeed > 0L) {
                            int batch = (int) Math.min(remainingToFeed, (long) Integer.MAX_VALUE);
                            ItemStack feed = template.copy();
                            feed.stackSize = batch;
                            Object ret = probe.mRetrievalSubmitItem.invoke(task, playerUuid, questEntry, feed);
                            int leftover;
                            if (ret == null) {
                                leftover = 0;
                            } else if (ret instanceof ItemStack) {
                                leftover = Math.max(0, ((ItemStack) ret).stackSize);
                            } else {
                                leftover = batch;
                            }
                            int consumedPass = Math.max(0, batch - leftover);
                            if (consumedPass <= 0) {
                                break;
                            }
                            totalConsumed += consumedPass;
                            remainingToFeed -= consumedPass;
                            anyConsumed = true;
                        }

                        res.consumedByReqIndex.put(Integer.valueOf(in.requirementIndex), Long.valueOf(totalConsumed));
                        res.unconsumedByReqIndex.put(Integer.valueOf(in.requirementIndex),
                            Long.valueOf(Math.max(0L, in.count - totalConsumed)));
                    }
                }
                ensureRetrievalCompletionIfFull(task, playerUuid, reqItems);
            } else if (probe.cTaskFluid != null && probe.cTaskFluid.isInstance(task)) {
                if (probe.mFluidSubmitFluid == null) {
                    res.ok = false;
                    res.message = "TaskFluid.submitFluid 反射方法不可用";
                    return res;
                }
                List<?> reqFluids = readListField(probe.fFluidRequiredFluids, task);
                if (inputs != null) {
                    for (QuestSubmitInput in : inputs) {
                        if (in == null || in.count <= 0L) continue;
                        FluidStack template = reconstructFluidStack(in, reqFluids);
                        if (template == null || template.getFluid() == null) continue;

                        long remainingToFeed = in.count;
                        long totalConsumed = 0L;
                        while (remainingToFeed > 0L) {
                            int batch = (int) Math.min(remainingToFeed, (long) Integer.MAX_VALUE);
                            FluidStack feed = template.copy();
                            feed.amount = batch;
                            Object ret = probe.mFluidSubmitFluid.invoke(task, playerUuid, questEntry, feed);
                            int leftover;
                            if (ret == null) {
                                leftover = 0;
                            } else if (ret instanceof FluidStack) {
                                leftover = Math.max(0, ((FluidStack) ret).amount);
                            } else {
                                leftover = batch;
                            }
                            int consumedPass = Math.max(0, batch - leftover);
                            if (consumedPass <= 0) {
                                break;
                            }
                            totalConsumed += consumedPass;
                            remainingToFeed -= consumedPass;
                            anyConsumed = true;
                        }

                        res.consumedByReqIndex.put(Integer.valueOf(in.requirementIndex), Long.valueOf(totalConsumed));
                        res.unconsumedByReqIndex.put(Integer.valueOf(in.requirementIndex),
                            Long.valueOf(Math.max(0L, in.count - totalConsumed)));
                    }
                }
                ensureFluidCompletionIfFull(task, playerUuid, reqFluids);
            } else {
                res.ok = false;
                res.message = "目标任务子项不是物品/流体提交任务";
                return res;
            }

            boolean taskDone = isTaskComplete(task, playerUuid);
            boolean questDone = checkAndCompleteQuest(questUuid, quest, playerUuid)
                || invokeBool(probe.mQuestIsComplete, quest, false, playerUuid);
            if (anyConsumed || taskDone || questDone) {
                syncPartyAndPlayer(playerUuid, questUuid);
            }

            res.taskCompleted = taskDone;
            res.questCompleted = questDone;
            res.newQuestState = computeQuestState(quest, playerUuid);
            res.ok = anyConsumed || taskDone || (inputs == null || inputs.isEmpty());
            res.message = res.ok
                ? (taskDone ? "任务子项提交并完成" : "已提交部分进度")
                : "BetterQuesting 拒绝了提交的物品/流体，未消耗部分将立即退回 AE";
            return res;
        } catch (Throwable t) {
            log.warn("[ext.quest] submitTaskOnMainThread error for quest={} task={}", questId, Integer.valueOf(taskIndex), t);
            res.ok = false;
            res.message = "提交任务发生异常: " + t.getMessage();
            return res;
        }
    }

    @Override
    public boolean markQuestClaimedAndSyncPartyOnMainThread(String questId, String playerName) {
        if (!isAvailable()) {
            return false;
        }
        UUID questUuid = parseUuid(questId);
        UUID playerUuid = resolvePlayerUuidInternal(playerName);
        if (questUuid == null || playerUuid == null) {
            return false;
        }
        Object quest = getQuestByUuid(questUuid);
        if (quest == null || probe.mQuestSetClaimed == null) {
            return false;
        }
        if (!invokeBool(probe.mQuestIsComplete, quest, false, playerUuid)) {
            return false;
        }
        if (invokeBool(probe.mQuestHasClaimed, quest, true, playerUuid)) {
            return false;
        }
        try {
            probe.mQuestSetClaimed.invoke(quest, playerUuid, Long.valueOf(System.currentTimeMillis()));
            syncPartyAndPlayer(playerUuid, questUuid);
            return true;
        } catch (Throwable t) {
            log.warn("[ext.quest] markQuestClaimed failed for quest={}", questId, t);
            return false;
        }
    }

    @Override
    public int getTotalQuestCountOnMainThread() {
        if (!isAvailable()) return 0;
        try {
            if (probe.mQuestDbKeySet != null) {
                Object keys = probe.mQuestDbKeySet.invoke(probe.questDatabaseInstance);
                if (keys instanceof Collection) {
                    return ((Collection<?>) keys).size();
                }
            }
            if (probe.mQuestDbEntrySet != null) {
                Object set = probe.mQuestDbEntrySet.invoke(probe.questDatabaseInstance);
                if (set instanceof Collection) {
                    return ((Collection<?>) set).size();
                }
            }
        } catch (Throwable ignored) {}
        return 0;
    }

    // ---- Internal Helpers ----

    private UUID resolvePlayerUuidInternal(String playerName) {
        if (playerName == null || playerName.trim().isEmpty()) {
            return null;
        }
        String clean = playerName.trim();
        try {
            return UUID.fromString(clean);
        } catch (IllegalArgumentException ignored) {}

        MinecraftServer server = MinecraftServer.getServer();
        if (server != null) {
            try {
                if (server.getConfigurationManager() != null && server.getConfigurationManager().playerEntityList != null) {
                    List<?> online = server.getConfigurationManager().playerEntityList;
                    for (int i = 0; i < online.size(); i++) {
                        Object o = online.get(i);
                        if (o instanceof EntityPlayerMP) {
                            EntityPlayerMP mp = (EntityPlayerMP) o;
                            if (clean.equalsIgnoreCase(mp.getCommandSenderName()) && mp.getUniqueID() != null) {
                                return mp.getUniqueID();
                            }
                        }
                    }
                }
            } catch (Throwable ignored) {}
        }

        // Check BetterQuesting's own NameCache if available (handles offline players accurately)
        if (probe.nameCacheInstance != null && probe.mNameCacheGetUuid != null) {
            try {
                Object u = probe.mNameCacheGetUuid.invoke(probe.nameCacheInstance, clean);
                if (u instanceof UUID) {
                    return (UUID) u;
                }
            } catch (Throwable ignored) {}
        }

        if (server != null) {
            try {
                if (server.func_152358_ax() != null) {
                    GameProfile gp = server.func_152358_ax().func_152655_a(clean);
                    if (gp != null && gp.getId() != null) {
                        return gp.getId();
                    }
                }
            } catch (Throwable ignored) {}
        }

        // Deterministic offline player UUID fallback
        return UUID.nameUUIDFromBytes(("OfflinePlayer:" + clean).getBytes(StandardCharsets.UTF_8));
    }

    private EntityPlayerMP findOnlinePlayer(UUID uuid) {
        if (uuid == null) return null;
        MinecraftServer server = MinecraftServer.getServer();
        if (server == null || server.getConfigurationManager() == null
            || server.getConfigurationManager().playerEntityList == null) {
            return null;
        }
        try {
            List<?> online = server.getConfigurationManager().playerEntityList;
            for (int i = 0; i < online.size(); i++) {
                Object o = online.get(i);
                if (o instanceof EntityPlayerMP) {
                    EntityPlayerMP mp = (EntityPlayerMP) o;
                    if (uuid.equals(mp.getUniqueID())) {
                        return mp;
                    }
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private UUID parseUuid(String raw) {
        if (raw == null || raw.trim().isEmpty()) return null;
        String clean = raw.trim();
        try {
            return UUID.fromString(clean);
        } catch (IllegalArgumentException ignored) {}
        if (probe.mUuidConverterDecode != null) {
            try {
                Object decoded = probe.mUuidConverterDecode.invoke(null, clean);
                if (decoded instanceof UUID) {
                    return (UUID) decoded;
                }
            } catch (Throwable ignored) {}
        }
        return null;
    }

    private Object getQuestByUuid(UUID questUuid) {
        if (questUuid == null || probe.mQuestDbGet == null) return null;
        try {
            return probe.mQuestDbGet.invoke(probe.questDatabaseInstance, questUuid);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private List<Map.Entry<UUID, Object>> getOrderedQuestLines() {
        List<Map.Entry<UUID, Object>> out = new ArrayList<Map.Entry<UUID, Object>>();
        try {
            Object raw = null;
            if (probe.mLineDbOrderedEntries != null) {
                raw = probe.mLineDbOrderedEntries.invoke(probe.questLineDatabaseInstance);
            } else if (probe.mLineDbEntrySet != null) {
                raw = probe.mLineDbEntrySet.invoke(probe.questLineDatabaseInstance);
            }
            if (raw instanceof Iterable) {
                for (Object item : (Iterable<?>) raw) {
                    if (item instanceof Map.Entry) {
                        Map.Entry<?, ?> me = (Map.Entry<?, ?>) item;
                        if (me.getKey() instanceof UUID && me.getValue() != null) {
                            out.add(new AbstractMap.SimpleImmutableEntry<UUID, Object>((UUID) me.getKey(), me.getValue()));
                        }
                    }
                }
            }
        } catch (Throwable t) {
            log.warn("[ext.quest] Failed reading QuestLineDatabase entries", t);
        }
        return out;
    }

    private Object findQuestLine(UUID lineUuid, String rawId) {
        if (lineUuid != null && probe.mLineDbGet != null) {
            try {
                Object found = probe.mLineDbGet.invoke(probe.questLineDatabaseInstance, lineUuid);
                if (found != null) return found;
            } catch (Throwable ignored) {}
        }
        for (Map.Entry<UUID, Object> e : getOrderedQuestLines()) {
            if (lineUuid != null && lineUuid.equals(e.getKey())) {
                return e.getValue();
            }
            if (e.getKey() != null && rawId.equalsIgnoreCase(e.getKey().toString())) {
                return e.getValue();
            }
        }
        return null;
    }

    private List<Map.Entry<UUID, Object>> getQuestLineEntries(Object line) {
        List<Map.Entry<UUID, Object>> out = new ArrayList<Map.Entry<UUID, Object>>();
        if (line == null || probe.mLineEntrySet == null) return out;
        try {
            Object raw = probe.mLineEntrySet.invoke(line);
            if (raw instanceof Iterable) {
                for (Object item : (Iterable<?>) raw) {
                    if (item instanceof Map.Entry) {
                        Map.Entry<?, ?> me = (Map.Entry<?, ?>) item;
                        if (me.getKey() instanceof UUID && me.getValue() != null) {
                            out.add(new AbstractMap.SimpleImmutableEntry<UUID, Object>((UUID) me.getKey(), me.getValue()));
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}
        return out;
    }

    private Map<UUID, LineRef> buildQuestToLineIndex() {
        Map<UUID, LineRef> map = new HashMap<UUID, LineRef>();
        for (Map.Entry<UUID, Object> le : getOrderedQuestLines()) {
            UUID lineUuid = le.getKey();
            Object line = le.getValue();
            if (lineUuid == null || line == null) continue;
            String lineIdStr = lineUuid.toString();
            String cleanName = stripColorCodes(translateText(readQuestLineName(line, lineIdStr)));
            if (cleanName.isEmpty()) cleanName = lineIdStr;
            LineRef ref = new LineRef(lineIdStr, cleanName);
            for (Map.Entry<UUID, Object> qe : getQuestLineEntries(line)) {
                if (qe.getKey() != null && !map.containsKey(qe.getKey())) {
                    map.put(qe.getKey(), ref);
                }
            }
        }
        return map;
    }

    private QuestExternalPrereq buildExternalPrereq(UUID reqUuid, UUID playerUuid, Map<UUID, LineRef> questToLine) {
        String reqId = reqUuid.toString();
        Object reqQuest = getQuestByUuid(reqUuid);
        String name = reqId;
        String iconKey = "";
        String state = QuestGraphNode.STATE_LOCKED;
        if (reqQuest != null) {
            name = stripColorCodes(translateText(readQuestStringProp(reqQuest, probe.propName, reqId)));
            if (name.isEmpty()) name = reqId;
            iconKey = readIconKeyFromProperty(reqQuest, probe.mQuestGetProperty);
            state = computeQuestState(reqQuest, playerUuid);
        }
        LineRef ref = questToLine.get(reqUuid);
        return new QuestExternalPrereq(
            reqId,
            name,
            iconKey,
            state,
            ref != null ? ref.lineId : "",
            ref != null ? ref.lineName : "");
    }

    private String computeQuestState(Object quest, UUID playerUuid) {
        if (quest == null || playerUuid == null) {
            return QuestGraphNode.STATE_LOCKED;
        }
        boolean complete = invokeBool(probe.mQuestIsComplete, quest, false, playerUuid);
        if (complete) {
            List<IdValueEntry> rewards = getDbEntries(invokeNoArg(probe.mQuestGetRewards, quest));
            if (!rewards.isEmpty() && !invokeBool(probe.mQuestHasClaimed, quest, false, playerUuid)) {
                return QuestGraphNode.STATE_UNCLAIMED;
            }
            return QuestGraphNode.STATE_COMPLETED;
        }
        boolean unlocked = invokeBool(probe.mQuestIsUnlocked, quest, false, playerUuid);
        return unlocked ? QuestGraphNode.STATE_UNLOCKED : QuestGraphNode.STATE_LOCKED;
    }

    private List<UUID> readQuestRequirements(Object quest) {
        List<UUID> out = new ArrayList<UUID>();
        Object raw = invokeNoArg(probe.mQuestGetRequirements, quest);
        if (raw instanceof Collection) {
            for (Object item : (Collection<?>) raw) {
                if (item instanceof UUID) {
                    out.add((UUID) item);
                }
            }
        } else if (raw instanceof UUID[]) {
            UUID[] arr = (UUID[]) raw;
            for (int i = 0; i < arr.length; i++) {
                if (arr[i] != null) out.add(arr[i]);
            }
        }
        return out;
    }

    private QuestTaskDto buildTaskDto(int index, int taskId, Object task, UUID playerUuid) {
        QuestTaskDto dto = new QuestTaskDto();
        dto.index = index;
        dto.taskId = taskId;
        dto.className = task.getClass().getSimpleName();
        dto.completed = isTaskComplete(task, playerUuid);

        if (probe.cTaskRetrieval != null && probe.cTaskRetrieval.isInstance(task)) {
            dto.type = QuestTaskDto.TYPE_RETRIEVAL;
            dto.consume = readBoolField(probe.fRetrievalConsume, task, false);
            dto.ignoreNbt = readBoolField(probe.fRetrievalIgnoreNbt, task, false);
            dto.partialMatch = readBoolField(probe.fRetrievalPartialMatch, task, false);
            dto.title = dto.consume ? "物品提交" : "物品检测";
            dto.submittable = !dto.completed;

            List<?> reqItems = readListField(probe.fRetrievalRequiredItems, task);
            int[] prog = readIntArray(probe.mRetrievalGetProgress, task, playerUuid);
            for (int i = 0; i < reqItems.size(); i++) {
                long done = (prog != null && i < prog.length) ? Math.max(0L, prog[i]) : 0L;
                QuestItemRequirement req = convertBigItemStack(i, reqItems.get(i), done, dto.completed);
                if (req != null) {
                    dto.items.add(req);
                }
            }
        } else if (probe.cTaskFluid != null && probe.cTaskFluid.isInstance(task)) {
            dto.type = QuestTaskDto.TYPE_FLUID;
            dto.consume = readBoolField(probe.fFluidConsume, task, false);
            dto.ignoreNbt = readBoolField(probe.fFluidIgnoreNbt, task, false);
            dto.title = dto.consume ? "流体提交" : "流体检测";
            dto.submittable = !dto.completed;

            List<?> reqFluids = readListField(probe.fFluidRequiredFluids, task);
            int[] prog = readIntArray(probe.mFluidGetProgress, task, playerUuid);
            for (int i = 0; i < reqFluids.size(); i++) {
                long done = (prog != null && i < prog.length) ? Math.max(0L, prog[i]) : 0L;
                QuestItemRequirement req = convertFluidStack(i, reqFluids.get(i), done, dto.completed);
                if (req != null) {
                    dto.items.add(req);
                }
            }
        } else if (probe.cTaskCheckbox != null && probe.cTaskCheckbox.isInstance(task)) {
            dto.type = QuestTaskDto.TYPE_CHECKBOX;
            dto.consume = false;
            dto.title = "复选框确认";
            dto.submittable = !dto.completed;
        } else {
            dto.type = QuestTaskDto.TYPE_OTHER;
            dto.consume = false;
            String unloc = readUnlocName(task);
            dto.title = !unloc.isEmpty() ? stripColorCodes(translateText(unloc)) : dto.className;
            dto.submittable = false;
        }
        return dto;
    }

    private QuestRewardDto buildRewardDto(int index, int rewardId, Object reward) {
        QuestRewardDto dto = new QuestRewardDto();
        dto.index = index;
        dto.rewardId = rewardId;
        dto.className = reward.getClass().getSimpleName();

        if (probe.cRewardItem != null && probe.cRewardItem.isInstance(reward)) {
            dto.type = QuestRewardDto.TYPE_ITEM;
            dto.title = "物品奖励";
            List<?> items = readListField(probe.fRewardItemItems, reward);
            boolean allOk = !items.isEmpty();
            for (int i = 0; i < items.size(); i++) {
                QuestItemRequirement req = convertBigItemStack(i, items.get(i), 0L, false);
                if (req == null || req.key == null || req.key.isEmpty()) {
                    allOk = false;
                } else {
                    dto.items.add(req);
                }
            }
            dto.aeClaimable = allOk;
        } else if (probe.cRewardChoice != null && probe.cRewardChoice.isInstance(reward)) {
            dto.type = QuestRewardDto.TYPE_CHOICE;
            dto.title = "多选一奖励";
            List<?> choices = readListField(probe.fRewardChoiceChoices, reward);
            boolean allOk = !choices.isEmpty();
            for (int i = 0; i < choices.size(); i++) {
                QuestItemRequirement req = convertBigItemStack(i, choices.get(i), 0L, false);
                if (req == null || req.key == null || req.key.isEmpty()) {
                    allOk = false;
                } else {
                    dto.items.add(req);
                }
            }
            dto.aeClaimable = allOk;
        } else {
            dto.type = QuestRewardDto.TYPE_OTHER;
            String unloc = readUnlocName(reward);
            dto.title = !unloc.isEmpty() ? stripColorCodes(translateText(unloc)) : dto.className;
            dto.aeClaimable = false;
        }
        return dto;
    }

    private QuestItemRequirement convertBigItemStack(int index, Object bigStackObj, long progress, boolean taskCompleted) {
        if (bigStackObj == null) return null;
        ItemStack base = extractBaseItemStack(bigStackObj);
        if (base == null || base.getItem() == null) {
            return null;
        }
        int required = Math.max(1, readBigStackCount(bigStackObj));
        int meta = base.getItemDamage() == OreDictionary.WILDCARD_VALUE ? 0 : base.getItemDamage();
        String reg = getItemRegistryName(base.getItem());
        String iconKey = "item:" + reg + "@" + meta;
        boolean hasNbt = base.hasTagCompound() && base.getTagCompound() != null;
        String nbtSuffix = hasNbt ? ("#" + Integer.toHexString(base.getTagCompound().hashCode())) : "";

        QuestItemRequirement req = new QuestItemRequirement();
        req.index = index;
        req.stackType = "item";
        req.iconKey = iconKey;
        req.key = iconKey + nbtSuffix;
        req.oreDict = readBigStackOreDict(bigStackObj);
        req.required = required;
        req.progress = taskCompleted ? required : Math.min(required, Math.max(0L, progress));
        req.remaining = Math.max(0L, req.required - req.progress);
        req.unit = "";
        req.hasNbt = hasNbt;
        req.nbtBase64 = serializeItemStackNbtBase64(base);

        String displayName = "";
        try {
            displayName = stripColorCodes(base.getDisplayName());
        } catch (Throwable ignored) {}
        if (displayName.isEmpty()) displayName = reg;
        if (assets != null && reg != null && !reg.isEmpty()) {
            assets.registerIconDescriptor(iconKey, "item", reg, meta);
            String zh = assets.getLocalizedName(iconKey);
            if (zh != null && !zh.isEmpty()) {
                displayName = zh;
            } else {
                assets.requestLocalizedName(iconKey, "item", reg, meta);
            }
        }
        req.displayName = displayName;
        return req;
    }

    private QuestItemRequirement convertFluidStack(int index, Object fluidStackObj, long progress, boolean taskCompleted) {
        if (!(fluidStackObj instanceof FluidStack)) return null;
        FluidStack fs = (FluidStack) fluidStackObj;
        Fluid fluid = fs.getFluid();
        if (fluid == null) return null;

        String fluidName = fluid.getName();
        if (fluidName == null || fluidName.isEmpty()) return null;
        String iconKey = "fluid:" + fluidName;
        boolean hasNbt = fs.tag != null;
        String nbtSuffix = hasNbt ? ("#" + Integer.toHexString(fs.tag.hashCode())) : "";

        QuestItemRequirement req = new QuestItemRequirement();
        req.index = index;
        req.stackType = "fluid";
        req.iconKey = iconKey;
        req.key = iconKey + nbtSuffix;
        req.oreDict = "";
        req.required = Math.max(1L, fs.amount);
        req.progress = taskCompleted ? req.required : Math.min(req.required, Math.max(0L, progress));
        req.remaining = Math.max(0L, req.required - req.progress);
        req.unit = "mB";
        req.hasNbt = hasNbt;

        String displayName = "";
        try {
            displayName = stripColorCodes(fs.getLocalizedName());
        } catch (Throwable ignored) {}
        if (displayName.isEmpty()) displayName = fluidName;
        if (assets != null) {
            assets.registerIconDescriptor(iconKey, "fluid", fluidName, 0);
            String zh = assets.getLocalizedName(iconKey);
            if (zh != null && !zh.isEmpty()) {
                displayName = zh;
            } else {
                assets.requestLocalizedName(iconKey, "fluid", fluidName, 0);
            }
        }
        req.displayName = displayName;
        return req;
    }

    private ItemStack reconstructItemStack(QuestSubmitInput in, List<?> reqItems) {
        if (in.nbtBase64 != null && !in.nbtBase64.trim().isEmpty()) {
            try {
                byte[] bytes = Base64.getDecoder().decode(in.nbtBase64.trim());
                NBTTagCompound tag = CompressedStreamTools.readCompressed(new ByteArrayInputStream(bytes));
                ItemStack exact = ItemStack.loadItemStackFromNBT(tag);
                if (exact != null && exact.getItem() != null) {
                    exact.stackSize = 1;
                    return exact;
                }
            } catch (Throwable ignored) {}
        }
        if (in.key != null && !in.key.trim().isEmpty()) {
            ItemStack parsed = parseItemKeyToStack(in.key.trim());
            if (parsed != null) {
                return parsed;
            }
        }
        if (reqItems != null && in.requirementIndex >= 0 && in.requirementIndex < reqItems.size()) {
            ItemStack base = extractBaseItemStack(reqItems.get(in.requirementIndex));
            if (base != null && base.getItem() != null) {
                ItemStack copy = base.copy();
                copy.stackSize = 1;
                return copy;
            }
        }
        return null;
    }

    private FluidStack reconstructFluidStack(QuestSubmitInput in, List<?> reqFluids) {
        if (reqFluids != null && in.requirementIndex >= 0 && in.requirementIndex < reqFluids.size()) {
            Object obj = reqFluids.get(in.requirementIndex);
            if (obj instanceof FluidStack) {
                FluidStack fs = ((FluidStack) obj).copy();
                fs.amount = 1;
                return fs;
            }
        }
        if (in.key != null && in.key.trim().startsWith("fluid:")) {
            String rest = in.key.trim().substring("fluid:".length());
            int hash = rest.indexOf('#');
            String fluidName = hash >= 0 ? rest.substring(0, hash) : rest;
            Fluid fluid = FluidRegistry.getFluid(fluidName);
            if (fluid != null) {
                return new FluidStack(fluid, 1);
            }
        }
        return null;
    }

    private void ensureRetrievalCompletionIfFull(Object task, UUID playerUuid, List<?> reqItems) {
        if (isTaskComplete(task, playerUuid) || reqItems == null || reqItems.isEmpty()) return;
        int[] prog = readIntArray(probe.mRetrievalGetProgress, task, playerUuid);
        if (prog == null || prog.length < reqItems.size()) return;
        for (int i = 0; i < reqItems.size(); i++) {
            int req = Math.max(1, readBigStackCount(reqItems.get(i)));
            if (prog[i] < req) return;
        }
        if (probe.mRetrievalSetComplete != null) {
            try {
                probe.mRetrievalSetComplete.invoke(task, playerUuid);
            } catch (Throwable ignored) {}
        }
    }

    private void ensureFluidCompletionIfFull(Object task, UUID playerUuid, List<?> reqFluids) {
        if (isTaskComplete(task, playerUuid) || reqFluids == null || reqFluids.isEmpty()) return;
        int[] prog = readIntArray(probe.mFluidGetProgress, task, playerUuid);
        if (prog == null || prog.length < reqFluids.size()) return;
        for (int i = 0; i < reqFluids.size(); i++) {
            Object o = reqFluids.get(i);
            int req = (o instanceof FluidStack) ? Math.max(1, ((FluidStack) o).amount) : 1;
            if (prog[i] < req) return;
        }
        if (probe.mFluidSetComplete != null) {
            try {
                probe.mFluidSetComplete.invoke(task, playerUuid);
            } catch (Throwable ignored) {}
        }
    }

    private boolean checkAndCompleteQuest(UUID questUuid, Object quest, UUID playerUuid) {
        if (quest == null || playerUuid == null || probe.mQuestSetComplete == null) {
            return false;
        }
        if (invokeBool(probe.mQuestIsComplete, quest, false, playerUuid)) {
            return false;
        }
        List<IdValueEntry> taskEntries = getDbEntries(invokeNoArg(probe.mQuestGetTasks, quest));
        int total = taskEntries.size();
        int done = 0;
        for (int i = 0; i < total; i++) {
            if (isTaskComplete(taskEntries.get(i).value, playerUuid)) {
                done++;
            }
        }
        String logic = readQuestLogicProp(quest, probe.propLogicTask, "AND");
        boolean satisfied;
        if ("OR".equals(logic)) {
            satisfied = total == 0 || done > 0;
        } else if ("XOR".equals(logic)) {
            satisfied = done == 1;
        } else if ("NOR".equals(logic)) {
            satisfied = done == 0;
        } else if ("NAND".equals(logic)) {
            satisfied = done < total;
        } else if ("XNOR".equals(logic)) {
            satisfied = done == 0 || done == total;
        } else {
            satisfied = done >= total;
        }
        if (!satisfied) {
            return false;
        }
        try {
            probe.mQuestSetComplete.invoke(quest, playerUuid, Long.valueOf(System.currentTimeMillis()));
            return true;
        } catch (Throwable t) {
            log.warn("[ext.quest] Failed invoking quest.setComplete for {}", questUuid, t);
            return false;
        }
    }

    private void syncPartyAndPlayer(UUID playerUuid, UUID questUuid) {
        // 1. Party sync via PartyManager.INSTANCE.getParty(uuid) & PartyManager.SyncPartyQuests(party, true)
        try {
            if (probe.partyManagerInstance != null && probe.mPartyGetParty != null && probe.mPartySyncQuests != null) {
                Object partyRaw = probe.mPartyGetParty.invoke(probe.partyManagerInstance, playerUuid);
                Object party = unwrapParty(partyRaw);
                if (party != null) {
                    Object target = Modifier.isStatic(probe.mPartySyncQuests.getModifiers())
                        ? null : probe.partyManagerInstance;
                    if (probe.partySyncHasBoolArg) {
                        probe.mPartySyncQuests.invoke(target, party, Boolean.TRUE);
                    } else {
                        probe.mPartySyncQuests.invoke(target, party);
                    }
                }
            }
        } catch (Throwable t) {
            if (log != null) {
                log.debug("[ext.quest] Party sync skipped/failed: {}", t.getMessage());
            }
        }

        // 2. Push quest progress sync packet to online client(s) if NetQuestSync is available
        try {
            if (questUuid != null && probe.mNetQuestQuickSync != null) {
                probe.mNetQuestQuickSync.invoke(null, questUuid, Boolean.FALSE, Boolean.TRUE);
            } else if (questUuid != null && probe.mNetQuestSendSync != null) {
                EntityPlayerMP mp = findOnlinePlayer(playerUuid);
                if (mp != null) {
                    probe.mNetQuestSendSync.invoke(null, mp, Collections.singleton(questUuid),
                        Boolean.FALSE, Boolean.TRUE);
                }
            }
        } catch (Throwable t) {
            if (log != null) {
                log.debug("[ext.quest] NetQuestSync skipped/failed: {}", t.getMessage());
            }
        }
    }

    private static Object unwrapParty(Object partyRaw) {
        if (partyRaw == null) return null;
        if (partyRaw instanceof Map.Entry) {
            return ((Map.Entry<?, ?>) partyRaw).getValue();
        }
        try {
            Method mVal = BqApiProbe.findMethod(partyRaw.getClass(), "getValue");
            if (mVal != null) {
                Object v = mVal.invoke(partyRaw);
                if (v != null) return v;
            }
        } catch (Throwable ignored) {}
        return partyRaw;
    }

    private String readQuestLineName(Object line, String fallback) {
        String s = invokeString(probe.mLineUnlocName, line);
        if (s.isEmpty() && probe.mLineGetProperty != null && probe.propName != null) {
            s = readPropString(probe.mLineGetProperty, line, probe.propName);
        }
        return s.isEmpty() ? fallback : s;
    }

    private String readQuestLineDesc(Object line) {
        String s = invokeString(probe.mLineUnlocDesc, line);
        if (s.isEmpty() && probe.mLineGetProperty != null && probe.propDesc != null) {
            s = readPropString(probe.mLineGetProperty, line, probe.propDesc);
        }
        return s;
    }

    private String readQuestStringProp(Object quest, Object propKey, String fallback) {
        String s = readPropString(probe.mQuestGetProperty, quest, propKey);
        return s.isEmpty() ? fallback : s;
    }

    private boolean readQuestBoolProp(Object quest, Object propKey, boolean def) {
        Object val = invokeProperty(probe.mQuestGetProperty, quest, propKey);
        return val instanceof Boolean ? ((Boolean) val).booleanValue() : def;
    }

    private int readQuestIntProp(Object quest, Object propKey, int def) {
        Object val = invokeProperty(probe.mQuestGetProperty, quest, propKey);
        return val instanceof Number ? ((Number) val).intValue() : def;
    }

    private String readQuestLogicProp(Object quest, Object propKey, String def) {
        Object val = invokeProperty(probe.mQuestGetProperty, quest, propKey);
        if (val == null) return def;
        String s = String.valueOf(val).trim().toUpperCase(Locale.ROOT);
        return s.isEmpty() ? def : s;
    }

    private String readIconKeyFromProperty(Object target, Method mGetProperty) {
        Object iconObj = invokeProperty(mGetProperty, target, probe.propIcon);
        ItemStack base = extractBaseItemStack(iconObj);
        if (base == null || base.getItem() == null) return "";
        int meta = base.getItemDamage() == OreDictionary.WILDCARD_VALUE ? 0 : base.getItemDamage();
        String reg = getItemRegistryName(base.getItem());
        String iconKey = "item:" + reg + "@" + meta;
        if (assets != null && reg != null && !reg.isEmpty()) {
            assets.registerIconDescriptor(iconKey, "item", reg, meta);
        }
        return iconKey;
    }

    private ItemStack extractBaseItemStack(Object bigStackObj) {
        if (bigStackObj == null) return null;
        if (bigStackObj instanceof ItemStack) {
            return (ItemStack) bigStackObj;
        }
        if (probe.mBigStackGetBaseStack != null) {
            try {
                Object res = probe.mBigStackGetBaseStack.invoke(bigStackObj);
                if (res instanceof ItemStack) return (ItemStack) res;
            } catch (Throwable ignored) {}
        }
        return null;
    }

    private int readBigStackCount(Object bigStackObj) {
        if (bigStackObj == null) return 1;
        if (bigStackObj instanceof ItemStack) {
            return Math.max(1, ((ItemStack) bigStackObj).stackSize);
        }
        if (probe.fBigStackSize != null) {
            try {
                int sz = probe.fBigStackSize.getInt(bigStackObj);
                if (sz > 0) return sz;
            } catch (Throwable ignored) {}
        }
        ItemStack base = extractBaseItemStack(bigStackObj);
        return base != null && base.stackSize > 0 ? base.stackSize : 1;
    }

    private String readBigStackOreDict(Object bigStackObj) {
        if (bigStackObj == null) return "";
        try {
            if (probe.mBigStackGetOreDict != null) {
                Object o = probe.mBigStackGetOreDict.invoke(bigStackObj);
                if (o != null) return String.valueOf(o).trim();
            }
            if (probe.fBigStackOreDict != null) {
                Object o = probe.fBigStackOreDict.get(bigStackObj);
                if (o != null) return String.valueOf(o).trim();
            }
        } catch (Throwable ignored) {}
        return "";
    }

    private boolean isTaskComplete(Object task, UUID playerUuid) {
        if (task == null || playerUuid == null) return false;
        if (probe.cTaskRetrieval != null && probe.cTaskRetrieval.isInstance(task) && probe.mRetrievalIsComplete != null) {
            return invokeBool(probe.mRetrievalIsComplete, task, false, playerUuid);
        }
        if (probe.cTaskFluid != null && probe.cTaskFluid.isInstance(task) && probe.mFluidIsComplete != null) {
            return invokeBool(probe.mFluidIsComplete, task, false, playerUuid);
        }
        if (probe.cTaskCheckbox != null && probe.cTaskCheckbox.isInstance(task) && probe.mCheckboxIsComplete != null) {
            return invokeBool(probe.mCheckboxIsComplete, task, false, playerUuid);
        }
        Method m = BqApiProbe.findMethod(task.getClass(), "isComplete", UUID.class);
        return invokeBool(m, task, false, playerUuid);
    }

    private static List<IdValueEntry> getDbEntries(Object db) {
        List<IdValueEntry> out = new ArrayList<IdValueEntry>();
        if (db == null) return out;
        try {
            Method mEntries = BqApiProbe.findMethod(db.getClass(), "getEntries");
            Object raw = mEntries != null ? mEntries.invoke(db) : null;
            if (raw == null) {
                Method mEntrySet = BqApiProbe.findMethod(db.getClass(), "entrySet");
                raw = mEntrySet != null ? mEntrySet.invoke(db) : null;
            }
            if (raw instanceof Iterable) {
                int fallbackId = 0;
                for (Object item : (Iterable<?>) raw) {
                    if (item == null) continue;
                    int id = fallbackId++;
                    Object val = null;
                    if (item instanceof Map.Entry) {
                        Map.Entry<?, ?> me = (Map.Entry<?, ?>) item;
                        if (me.getKey() instanceof Number) {
                            id = ((Number) me.getKey()).intValue();
                        }
                        val = me.getValue();
                    } else {
                        Method mId = BqApiProbe.findMethod(item.getClass(), "getID");
                        Method mVal = BqApiProbe.findMethod(item.getClass(), "getValue");
                        if (mId != null) {
                            Object idObj = mId.invoke(item);
                            if (idObj instanceof Number) id = ((Number) idObj).intValue();
                        }
                        if (mVal != null) {
                            val = mVal.invoke(item);
                        }
                    }
                    if (val != null) {
                        out.add(new IdValueEntry(id, val));
                    }
                }
            }
        } catch (Throwable ignored) {}
        return out;
    }

    private static Object invokeNoArg(Method m, Object target) {
        if (m == null || target == null) return null;
        try {
            return m.invoke(target);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Object invokeProperty(Method mGetProp, Object target, Object propKey) {
        if (mGetProp == null || target == null || propKey == null) return null;
        try {
            return mGetProp.invoke(target, propKey);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String readPropString(Method mGetProp, Object target, Object propKey) {
        Object val = invokeProperty(mGetProp, target, propKey);
        return val != null ? String.valueOf(val) : "";
    }

    private static String invokeString(Method m, Object target) {
        Object val = invokeNoArg(m, target);
        return val != null ? String.valueOf(val) : "";
    }

    private static int invokeInt(Method m, Object target, int def) {
        Object val = invokeNoArg(m, target);
        return val instanceof Number ? ((Number) val).intValue() : def;
    }

    private static boolean invokeBool(Method m, Object target, boolean def, Object... args) {
        if (m == null || target == null) return def;
        try {
            Object val = m.invoke(target, args);
            return val instanceof Boolean ? ((Boolean) val).booleanValue() : def;
        } catch (Throwable ignored) {
            return def;
        }
    }

    private static boolean readBoolField(Field f, Object target, boolean def) {
        if (f == null || target == null) return def;
        try {
            return f.getBoolean(target);
        } catch (Throwable ignored) {
            return def;
        }
    }

    private static List<?> readListField(Field f, Object target) {
        if (f == null || target == null) return Collections.emptyList();
        try {
            Object val = f.get(target);
            if (val instanceof List) {
                return (List<?>) val;
            }
        } catch (Throwable ignored) {}
        return Collections.emptyList();
    }

    private static int[] readIntArray(Method m, Object target, UUID playerUuid) {
        if (m == null || target == null || playerUuid == null) return null;
        try {
            Object val = m.invoke(target, playerUuid);
            if (val instanceof int[]) {
                return (int[]) val;
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static String readUnlocName(Object obj) {
        if (obj == null) return "";
        try {
            Method m = BqApiProbe.findMethod(obj.getClass(), "getUnlocalisedName");
            if (m != null) {
                Object v = m.invoke(obj);
                if (v != null) return String.valueOf(v);
            }
        } catch (Throwable ignored) {}
        return "";
    }

    private static ItemStack parseItemKeyToStack(String key) {
        String body = key.startsWith("item:") ? key.substring("item:".length()) : key;
        int hash = body.indexOf('#');
        if (hash >= 0) body = body.substring(0, hash);
        int at = body.lastIndexOf('@');
        String regName = at > 0 ? body.substring(0, at) : body;
        int meta = 0;
        if (at > 0 && at + 1 < body.length()) {
            try {
                meta = Integer.parseInt(body.substring(at + 1));
            } catch (NumberFormatException ignored) {}
        }
        Item item = (Item) Item.itemRegistry.getObject(regName);
        if (item == null) {
            int colon = regName.indexOf(':');
            if (colon > 0) {
                item = GameRegistry.findItem(regName.substring(0, colon), regName.substring(colon + 1));
            }
        }
        if (item == null) return null;
        return new ItemStack(item, 1, Math.max(0, meta));
    }

    private static String serializeItemStackNbtBase64(ItemStack stack) {
        if (stack == null || stack.getItem() == null) return null;
        try {
            ItemStack one = stack.copy();
            one.stackSize = 1;
            NBTTagCompound tag = new NBTTagCompound();
            one.writeToNBT(tag);
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            CompressedStreamTools.writeCompressed(tag, bos);
            return Base64.getEncoder().encodeToString(bos.toByteArray());
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String getItemRegistryName(Item item) {
        if (item == null) return "unknown:item";
        try {
            GameRegistry.UniqueIdentifier uid = GameRegistry.findUniqueIdentifierFor(item);
            if (uid != null && uid.modId != null && uid.name != null) {
                return uid.modId + ":" + uid.name;
            }
        } catch (Throwable ignored) {}
        try {
            String name = Item.itemRegistry.getNameForObject(item);
            if (name != null && !name.isEmpty()) return name;
        } catch (Throwable ignored) {}
        return "unknown:item";
    }

    private static String translateText(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        try {
            if (StatCollector.canTranslate(raw)) {
                String tr = StatCollector.translateToLocal(raw);
                if (tr != null && !tr.isEmpty()) {
                    return tr;
                }
            }
        } catch (Throwable ignored) {}
        return raw;
    }

    public static String extractFirstColorCode(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        Matcher m = MC_COLOR_FIRST.matcher(raw);
        return m.find() ? m.group() : "";
    }

    public static String stripColorCodes(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        return MC_COLOR_ALL.matcher(raw).replaceAll("").trim();
    }
}
