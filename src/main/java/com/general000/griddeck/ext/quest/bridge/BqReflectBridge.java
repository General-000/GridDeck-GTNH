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
import com.general000.griddeck.ext.quest.model.QuestLangKeys;
import com.general000.griddeck.ext.quest.model.QuestLineSummary;
import com.general000.griddeck.ext.quest.model.QuestRewardDto;
import com.general000.griddeck.ext.quest.model.QuestSearchHit;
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

    private static final class GraphTopologyCache {
        final int questCount;
        final int lineCount;
        final String langFingerprint;
        final Map<UUID, LineRef> questToLine;
        final Map<UUID, List<UUID>> reverseDependents;

        GraphTopologyCache(int questCount, int lineCount, String langFingerprint,
            Map<UUID, LineRef> questToLine, Map<UUID, List<UUID>> reverseDependents) {
            this.questCount = questCount;
            this.lineCount = lineCount;
            this.langFingerprint = langFingerprint;
            this.questToLine = questToLine;
            this.reverseDependents = reverseDependents;
        }
    }

    private final BqApiProbe probe;
    private final AssetRegistry assets;
    private final Logger log;
    private volatile GraphTopologyCache topologyCache;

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
    public String getHealthStatus() {
        return probe != null ? probe.healthStatus() : "FAILED";
    }

    @Override
    public String getDetectedVersion() {
        return BqApiProbe.detectBetterQuestingModVersion();
    }

    @Override
    public String getHealthDetail() {
        return probe != null ? probe.healthDetail() : unavailableReason();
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

            String rawName = readQuestLineName(line, "");
            String lineNameKey = QuestLangKeys.questLineNameKey(lineUuid);
            String translatedName = resolveLocalizedText(lineNameKey, rawName);
            sum.colorCode = extractFirstColorCodeWithFallback(translatedName, rawName);
            sum.name = stripColorCodes(translatedName);
            if (sum.name.isEmpty()) sum.name = sum.lineId;
            sum.enName = resolveEnglishFallbackName(lineNameKey, rawName);

            String rawDesc = readQuestLineDesc(line);
            String lineDescKey = QuestLangKeys.questLineDescKey(lineUuid);
            sum.description = QuestLangKeys.toPlainDescription(resolveLocalizedText(lineDescKey, rawDesc));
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
        UUID parsedLineUuid = parseUuid(lineId);
        Map.Entry<UUID, Object> lineEntryFound = findQuestLineEntry(parsedLineUuid, lineId.trim());
        if (lineEntryFound == null || lineEntryFound.getValue() == null) {
            return null;
        }
        UUID lineUuid = lineEntryFound.getKey() != null ? lineEntryFound.getKey() : parsedLineUuid;
        Object line = lineEntryFound.getValue();
        UUID playerUuid = resolvePlayerUuidInternal(playerName);
        Map<UUID, LineRef> questToLine = getOrBuildTopologyCache().questToLine;

        QuestGraphData data = new QuestGraphData();
        data.lineId = lineUuid != null ? lineUuid.toString() : lineId.trim();
        String rawLineName = readQuestLineName(line, "");
        String lineNameKey = QuestLangKeys.questLineNameKey(lineUuid);
        String translatedName = resolveLocalizedText(lineNameKey, rawLineName);
        data.colorCode = extractFirstColorCodeWithFallback(translatedName, rawLineName);
        data.name = stripColorCodes(translatedName);
        if (data.name.isEmpty()) data.name = data.lineId;
        data.enName = resolveEnglishFallbackName(lineNameKey, rawLineName);
        String rawLineDesc = readQuestLineDesc(line);
        String translatedLineDesc = resolveLocalizedText(QuestLangKeys.questLineDescKey(lineUuid), rawLineDesc);
        data.richDescription = QuestLangKeys.normalizeRichDescription(translatedLineDesc);
        data.description = QuestLangKeys.toPlainDescription(translatedLineDesc);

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

            String qRawName = readQuestStringProp(quest, probe.propName, "");
            String qNameKey = QuestLangKeys.questNameKey(qUuid);
            String qTranslated = resolveLocalizedText(qNameKey, qRawName);
            node.colorCode = extractFirstColorCodeWithFallback(qTranslated, qRawName);
            node.name = stripColorCodes(qTranslated);
            if (node.name.isEmpty()) node.name = node.questId;
            node.enName = resolveEnglishFallbackName(qNameKey, qRawName);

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
        GraphTopologyCache topo = getOrBuildTopologyCache();
        Map<UUID, LineRef> questToLine = topo.questToLine;

        QuestDetail detail = new QuestDetail();
        detail.questId = questUuid.toString();

        String qRawName = readQuestStringProp(quest, probe.propName, "");
        String qNameKey = QuestLangKeys.questNameKey(questUuid);
        String qTranslatedName = resolveLocalizedText(qNameKey, qRawName);
        detail.colorCode = extractFirstColorCodeWithFallback(qTranslatedName, qRawName);
        detail.name = stripColorCodes(qTranslatedName);
        if (detail.name.isEmpty()) detail.name = detail.questId;
        detail.enName = resolveEnglishFallbackName(qNameKey, qRawName);

        String qRawDesc = readQuestStringProp(quest, probe.propDesc, "");
        String qDescKey = QuestLangKeys.questDescKey(questUuid);
        String qTranslatedDesc = resolveLocalizedText(qDescKey, qRawDesc);
        detail.richDescription = QuestLangKeys.normalizeRichDescription(qTranslatedDesc);
        detail.description = QuestLangKeys.toPlainDescription(qTranslatedDesc);

        LineRef currentLineRef = questToLine.get(questUuid);
        if (currentLineRef != null) {
            detail.lineId = currentLineRef.lineId;
            detail.lineName = currentLineRef.lineName;
        }

        detail.isMain = readQuestBoolProp(quest, probe.propMain, false);
        detail.iconKey = readIconKeyFromProperty(quest, probe.mQuestGetProperty);
        detail.state = computeQuestState(quest, playerUuid);
        detail.taskLogic = readQuestLogicProp(quest, probe.propLogicTask, "AND");
        detail.questLogic = readQuestLogicProp(quest, probe.propLogicQuest, "AND");
        detail.repeatable = readQuestIntProp(quest, probe.propRepeatTime, -1) >= 0;

        // Party info (safely wrapped)
        populatePartyInfo(detail, playerUuid);

        // Prerequisites
        List<UUID> reqs = readQuestRequirements(quest);
        for (UUID reqUuid : reqs) {
            if (reqUuid == null) continue;
            detail.prereqs.add(reqUuid.toString());
            detail.prereqDetails.add(buildExternalPrereq(reqUuid, playerUuid, questToLine));
        }

        // Reverse edges: O(deg) lookup from cached reverseDependents map (zero 3,500+ full scan!)
        List<QuestExternalPrereq> sameLineDeps = new ArrayList<QuestExternalPrereq>();
        List<QuestExternalPrereq> otherLineDeps = new ArrayList<QuestExternalPrereq>();
        List<UUID> depUuids = topo.reverseDependents.get(questUuid);
        if (depUuids != null) {
            for (int i = 0; i < depUuids.size(); i++) {
                UUID otherUuid = depUuids.get(i);
                if (otherUuid == null || otherUuid.equals(questUuid)) continue;
                QuestExternalPrereq dep = buildExternalPrereq(otherUuid, playerUuid, questToLine);
                if (currentLineRef != null && currentLineRef.lineId.equals(dep.lineId)) {
                    sameLineDeps.add(dep);
                } else {
                    otherLineDeps.add(dep);
                }
            }
        }
        detail.dependents.addAll(sameLineDeps);
        detail.dependents.addAll(otherLineDeps);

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
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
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
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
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
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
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
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            log.warn("[ext.quest] markQuestClaimed failed for quest={}", questId, t);
            return false;
        }
    }

    @Override
    public boolean unclaimQuestAndSyncPartyOnMainThread(String questId, String playerName) {
        if (!isAvailable()) {
            return false;
        }
        UUID questUuid = parseUuid(questId);
        UUID playerUuid = resolvePlayerUuidInternal(playerName);
        if (questUuid == null || playerUuid == null) {
            return false;
        }
        Object quest = getQuestByUuid(questUuid);
        if (quest == null) {
            return false;
        }
        try {
            if (probe.mQuestGetCompletionInfo != null && probe.mQuestSetCompletionInfo != null) {
                Object rawInfo = probe.mQuestGetCompletionInfo.invoke(quest, playerUuid);
                if (rawInfo instanceof NBTTagCompound) {
                    NBTTagCompound tag = (NBTTagCompound) ((NBTTagCompound) rawInfo).copy();
                    tag.setBoolean("claimed", false);
                    tag.setLong("timestamp", 0L);
                    probe.mQuestSetCompletionInfo.invoke(quest, playerUuid, tag);
                    syncPartyAndPlayer(playerUuid, questUuid);
                    return !invokeBool(probe.mQuestHasClaimed, quest, true, playerUuid);
                }
            }
            if (probe.mQuestSetClaimed != null) {
                probe.mQuestSetClaimed.invoke(quest, playerUuid, Long.valueOf(-1L));
                syncPartyAndPlayer(playerUuid, questUuid);
                return !invokeBool(probe.mQuestHasClaimed, quest, true, playerUuid);
            }
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            if (log != null) {
                log.warn("[ext.quest] unclaimQuestAndSyncParty failed for quest={}", questId, t);
            }
        }
        return false;
    }

    @Override
    public boolean areSamePartyOnMainThread(String playerA, String playerB) {
        if (playerA == null || playerB == null || playerA.trim().isEmpty() || playerB.trim().isEmpty()) {
            return false;
        }
        if (playerA.trim().equalsIgnoreCase(playerB.trim())) {
            return true;
        }
        if (!isAvailable() || probe.partyManagerInstance == null || probe.mPartyGetParty == null) {
            return false;
        }
        UUID uuidA = resolvePlayerUuidInternal(playerA);
        UUID uuidB = resolvePlayerUuidInternal(playerB);
        if (uuidA == null || uuidB == null) {
            return false;
        }
        if (uuidA.equals(uuidB)) {
            return true;
        }
        try {
            Object partyRaw = probe.mPartyGetParty.invoke(probe.partyManagerInstance, uuidA);
            Object party = unwrapParty(partyRaw);
            if (party == null) {
                return false;
            }
            Method mGetMembers = BqApiProbe.findMethod(party.getClass(), "getMembers");
            Method mGetStatus = BqApiProbe.findMethod(party.getClass(), "getStatus", UUID.class);
            if (mGetMembers == null) {
                return false;
            }
            Object rawMembers = mGetMembers.invoke(party);
            if (!(rawMembers instanceof Iterable)) {
                return false;
            }
            for (Object item : (Iterable<?>) rawMembers) {
                if (uuidB.equals(item)) {
                    if (mGetStatus != null) {
                        Object status = mGetStatus.invoke(party, uuidB);
                        if (status != null && "INVITE".equalsIgnoreCase(String.valueOf(status))) {
                            return false;
                        }
                    }
                    return true;
                }
            }
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            if (log != null) {
                log.debug("[ext.quest] areSamePartyOnMainThread check failed: {}", t.getMessage());
            }
        }
        return false;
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
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
        }
        return 0;
    }

    @Override
    public List<QuestSearchHit> searchQuestsOnMainThread(String query, String stateFilter, boolean mainOnly,
        int limit, String playerName) {
        if (!isAvailable()) {
            return Collections.emptyList();
        }
        UUID playerUuid = resolvePlayerUuidInternal(playerName);
        String cleanQuery = query != null ? query.trim().toLowerCase(Locale.ROOT) : "";
        String[] tokens = cleanQuery.isEmpty() ? new String[0] : cleanQuery.split("\\s+");
        String cleanState = stateFilter != null ? stateFilter.trim().toUpperCase(Locale.ROOT) : "";
        boolean filterState = !cleanState.isEmpty() && !"ALL".equals(cleanState);
        int effLimit = limit <= 0 ? Integer.MAX_VALUE : limit;

        List<QuestSearchHit> out = new ArrayList<QuestSearchHit>();
        Set<UUID> visited = new LinkedHashSet<UUID>();

        for (Map.Entry<UUID, Object> le : getOrderedQuestLines()) {
            UUID lineUuid = le.getKey();
            Object line = le.getValue();
            if (lineUuid == null || line == null) continue;

            String lineIdStr = lineUuid.toString();
            String lineRawName = readQuestLineName(line, "");
            String lineNameKey = QuestLangKeys.questLineNameKey(lineUuid);
            String lineTranslated = resolveLocalizedText(lineNameKey, lineRawName);
            String lineName = stripColorCodes(lineTranslated);
            if (lineName.isEmpty()) lineName = lineIdStr;
            String lineEnName = resolveEnglishFallbackName(lineNameKey, lineRawName);
            String lineHaystack = (lineName + " " + lineEnName).toLowerCase(Locale.ROOT);

            for (Map.Entry<UUID, Object> qe : getQuestLineEntries(line)) {
                UUID qUuid = qe.getKey();
                if (qUuid == null || !visited.add(qUuid)) continue;
                Object quest = getQuestByUuid(qUuid);
                if (quest == null) continue;

                boolean isMain = readQuestBoolProp(quest, probe.propMain, false);
                if (mainOnly && !isMain) continue;

                String state = computeQuestState(quest, playerUuid);
                if (filterState && !cleanState.equals(state)) continue;

                String qIdStr = qUuid.toString();
                String qRawName = readQuestStringProp(quest, probe.propName, "");
                String qNameKey = QuestLangKeys.questNameKey(qUuid);
                String qTranslated = resolveLocalizedText(qNameKey, qRawName);
                String qColor = extractFirstColorCodeWithFallback(qTranslated, qRawName);
                String qName = stripColorCodes(qTranslated);
                if (qName.isEmpty()) qName = qIdStr;
                String qEnName = resolveEnglishFallbackName(qNameKey, qRawName);

                if (tokens.length > 0) {
                    String baseHaystack = (qName + " " + qEnName + " " + qIdStr + " " + lineHaystack)
                        .toLowerCase(Locale.ROOT);
                    if (!matchesAllTokens(baseHaystack, tokens)) {
                        String taskItemsHaystack = collectTaskItemNamesLower(quest);
                        if (taskItemsHaystack.isEmpty()
                            || !matchesAllTokens(baseHaystack + " " + taskItemsHaystack, tokens)) {
                            continue;
                        }
                    }
                }

                QuestSearchHit hit = new QuestSearchHit();
                hit.questId = qIdStr;
                hit.name = qName;
                hit.enName = qEnName;
                hit.colorCode = qColor;
                hit.lineId = lineIdStr;
                hit.lineName = lineName;
                hit.state = state;
                hit.isMain = isMain;
                hit.iconKey = readIconKeyFromProperty(quest, probe.mQuestGetProperty);
                out.add(hit);

                if (out.size() >= effLimit) {
                    return out;
                }
            }
        }
        return out;
    }

    @Override
    public List<String> listUnclaimedQuestIdsOnMainThread(String lineIdFilter, String playerName) {
        if (!isAvailable()) {
            return Collections.emptyList();
        }
        UUID playerUuid = resolvePlayerUuidInternal(playerName);
        if (playerUuid == null) {
            return Collections.emptyList();
        }
        Set<String> unclaimed = new LinkedHashSet<String>();
        String cleanLineId = lineIdFilter != null ? lineIdFilter.trim() : "";

        if (!cleanLineId.isEmpty()) {
            Map.Entry<UUID, Object> lineFound = findQuestLineEntry(parseUuid(cleanLineId), cleanLineId);
            if (lineFound == null || lineFound.getValue() == null) {
                return Collections.emptyList();
            }
            collectUnclaimedInLine(lineFound.getValue(), playerUuid, unclaimed);
            return new ArrayList<String>(unclaimed);
        }

        for (Map.Entry<UUID, Object> le : getOrderedQuestLines()) {
            if (le.getValue() != null) {
                collectUnclaimedInLine(le.getValue(), playerUuid, unclaimed);
            }
        }
        return new ArrayList<String>(unclaimed);
    }

    // ---- Internal Helpers ----

    private UUID resolvePlayerUuidInternal(String playerName) {
        if (playerName == null || playerName.trim().isEmpty()) {
            return null;
        }
        String clean = playerName.trim();
        try {
            return UUID.fromString(clean);
        } catch (IllegalArgumentException ignored) {
            // Expected when caller passes a Minecraft username instead of a canonical UUID string.
        }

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
            } catch (Throwable t) {
                if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            }
        }

        // Check BetterQuesting's own NameCache if available (handles offline players accurately)
        if (probe.nameCacheInstance != null && probe.mNameCacheGetUuid != null) {
            try {
                Object u = probe.mNameCacheGetUuid.invoke(probe.nameCacheInstance, clean);
                if (u instanceof UUID) {
                    return (UUID) u;
                }
            } catch (Throwable t) {
                if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            }
        }

        if (server != null) {
            try {
                if (server.func_152358_ax() != null) {
                    GameProfile gp = server.func_152358_ax().func_152655_a(clean);
                    if (gp != null && gp.getId() != null) {
                        return gp.getId();
                    }
                }
            } catch (Throwable t) {
                if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            }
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
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
        }
        return null;
    }

    private UUID parseUuid(String raw) {
        if (raw == null || raw.trim().isEmpty()) return null;
        String clean = raw.trim();
        try {
            return UUID.fromString(clean);
        } catch (IllegalArgumentException ignored) {
            // Fall through to BetterQuesting's compact UUID decoder when not canonical RFC-4122.
        }
        if (probe.mUuidConverterDecode != null) {
            try {
                Object decoded = probe.mUuidConverterDecode.invoke(null, clean);
                if (decoded instanceof UUID) {
                    return (UUID) decoded;
                }
            } catch (Throwable t) {
                if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            }
        }
        return null;
    }

    private Object getQuestByUuid(UUID questUuid) {
        if (questUuid == null || probe.mQuestDbGet == null) return null;
        try {
            return probe.mQuestDbGet.invoke(probe.questDatabaseInstance, questUuid);
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            return null;
        }
    }

    private List<Map.Entry<UUID, Object>> getAllQuests() {
        List<Map.Entry<UUID, Object>> out = new ArrayList<Map.Entry<UUID, Object>>();
        try {
            if (probe.mQuestDbEntrySet != null) {
                Object raw = probe.mQuestDbEntrySet.invoke(probe.questDatabaseInstance);
                if (raw instanceof Iterable) {
                    for (Object item : (Iterable<?>) raw) {
                        if (item instanceof Map.Entry) {
                            Map.Entry<?, ?> me = (Map.Entry<?, ?>) item;
                            if (me.getKey() instanceof UUID && me.getValue() != null) {
                                out.add(new AbstractMap.SimpleImmutableEntry<UUID, Object>((UUID) me.getKey(), me.getValue()));
                            }
                        }
                    }
                    return out;
                }
            }
            if (probe.mQuestDbKeySet != null) {
                Object keys = probe.mQuestDbKeySet.invoke(probe.questDatabaseInstance);
                if (keys instanceof Iterable) {
                    for (Object k : (Iterable<?>) keys) {
                        if (k instanceof UUID) {
                            Object q = getQuestByUuid((UUID) k);
                            if (q != null) {
                                out.add(new AbstractMap.SimpleImmutableEntry<UUID, Object>((UUID) k, q));
                            }
                        }
                    }
                }
            }
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            if (log != null) {
                log.warn("[ext.quest] Failed reading QuestDatabase entries", t);
            }
        }
        return out;
    }

    private void collectUnclaimedInLine(Object line, UUID playerUuid, Set<String> out) {
        for (Map.Entry<UUID, Object> qe : getQuestLineEntries(line)) {
            UUID qUuid = qe.getKey();
            if (qUuid == null) continue;
            Object quest = getQuestByUuid(qUuid);
            if (quest != null && QuestGraphNode.STATE_UNCLAIMED.equals(computeQuestState(quest, playerUuid))) {
                out.add(qUuid.toString());
            }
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
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            log.warn("[ext.quest] Failed reading QuestLineDatabase entries", t);
        }
        return out;
    }

    private Map.Entry<UUID, Object> findQuestLineEntry(UUID lineUuid, String rawId) {
        if (lineUuid != null && probe.mLineDbGet != null) {
            try {
                Object found = probe.mLineDbGet.invoke(probe.questLineDatabaseInstance, lineUuid);
                if (found != null) {
                    return new AbstractMap.SimpleImmutableEntry<UUID, Object>(lineUuid, found);
                }
            } catch (Throwable t) {
                if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            }
        }
        for (Map.Entry<UUID, Object> e : getOrderedQuestLines()) {
            if (lineUuid != null && lineUuid.equals(e.getKey())) {
                return e;
            }
            if (e.getKey() != null && rawId.equalsIgnoreCase(e.getKey().toString())) {
                return e;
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
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
        }
        return out;
    }

    private Map<UUID, LineRef> buildQuestToLineIndex() {
        Map<UUID, LineRef> map = new HashMap<UUID, LineRef>();
        for (Map.Entry<UUID, Object> le : getOrderedQuestLines()) {
            UUID lineUuid = le.getKey();
            Object line = le.getValue();
            if (lineUuid == null || line == null) continue;
            String lineIdStr = lineUuid.toString();
            String rawLineName = readQuestLineName(line, "");
            String cleanName = stripColorCodes(resolveLocalizedText(QuestLangKeys.questLineNameKey(lineUuid), rawLineName));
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

    private GraphTopologyCache getOrBuildTopologyCache() {
        int qCount = getTotalQuestCountOnMainThread();
        List<Map.Entry<UUID, Object>> orderedLines = getOrderedQuestLines();
        int lCount = orderedLines.size();
        String langFp = assets != null ? String.valueOf(assets.translationFingerprint()) : "";

        GraphTopologyCache existing = this.topologyCache;
        if (existing != null
            && existing.questCount == qCount
            && existing.lineCount == lCount
            && existing.langFingerprint.equals(langFp)) {
            return existing;
        }

        Map<UUID, LineRef> qToLine = buildQuestToLineIndex();
        Map<UUID, List<UUID>> revDeps = new HashMap<UUID, List<UUID>>();
        for (Map.Entry<UUID, Object> qEntry : getAllQuests()) {
            UUID dependentUuid = qEntry.getKey();
            Object dependentQuest = qEntry.getValue();
            if (dependentUuid == null || dependentQuest == null) continue;
            List<UUID> reqs = readQuestRequirements(dependentQuest);
            for (int i = 0; i < reqs.size(); i++) {
                UUID prereqUuid = reqs.get(i);
                if (prereqUuid == null || prereqUuid.equals(dependentUuid)) continue;
                List<UUID> list = revDeps.get(prereqUuid);
                if (list == null) {
                    list = new ArrayList<UUID>(4);
                    revDeps.put(prereqUuid, list);
                }
                if (!list.contains(dependentUuid)) {
                    list.add(dependentUuid);
                }
            }
        }
        GraphTopologyCache rebuilt = new GraphTopologyCache(qCount, lCount, langFp, qToLine, revDeps);
        this.topologyCache = rebuilt;
        return rebuilt;
    }

    private QuestExternalPrereq buildExternalPrereq(UUID reqUuid, UUID playerUuid, Map<UUID, LineRef> questToLine) {
        String reqId = reqUuid.toString();
        Object reqQuest = getQuestByUuid(reqUuid);
        String name = reqId;
        String enName = "";
        String iconKey = "";
        String state = QuestGraphNode.STATE_LOCKED;
        if (reqQuest != null) {
            String rawName = readQuestStringProp(reqQuest, probe.propName, "");
            String qNameKey = QuestLangKeys.questNameKey(reqUuid);
            name = stripColorCodes(resolveLocalizedText(qNameKey, rawName));
            if (name.isEmpty()) name = reqId;
            enName = resolveEnglishFallbackName(qNameKey, rawName);
            iconKey = readIconKeyFromProperty(reqQuest, probe.mQuestGetProperty);
            state = computeQuestState(reqQuest, playerUuid);
        }
        LineRef ref = questToLine.get(reqUuid);
        return new QuestExternalPrereq(
            reqId,
            name,
            enName,
            iconKey,
            state,
            ref != null ? ref.lineId : "",
            ref != null ? ref.lineName : "");
    }

    private void populatePartyInfo(QuestDetail detail, UUID playerUuid) {
        if (detail == null || playerUuid == null) return;
        if (probe.partyManagerInstance == null || probe.mPartyGetParty == null) return;
        try {
            Object partyRaw = probe.mPartyGetParty.invoke(probe.partyManagerInstance, playerUuid);
            Object party = unwrapParty(partyRaw);
            if (party == null) return;

            String pName = "";
            if (probe.propName != null) {
                Method mGetProps = BqApiProbe.findMethod(party.getClass(), "getProperties");
                if (mGetProps != null) {
                    Object props = mGetProps.invoke(party);
                    if (props != null) {
                        Method mGetProp = findPropertyMethod(props.getClass());
                        if (mGetProp != null) {
                            Object val = mGetProp.invoke(props, probe.propName);
                            if (val != null) pName = String.valueOf(val);
                        }
                    }
                }
                if (pName.isEmpty()) {
                    Method mGetProp = findPropertyMethod(party.getClass());
                    if (mGetProp != null) {
                        Object val = mGetProp.invoke(party, probe.propName);
                        if (val != null) pName = String.valueOf(val);
                    }
                }
            }
            if (pName.isEmpty()) {
                Method mGetName = BqApiProbe.findMethod(party.getClass(), "getName");
                if (mGetName != null) {
                    Object val = mGetName.invoke(party);
                    if (val != null) pName = String.valueOf(val);
                }
            }
            detail.partyName = stripColorCodes(pName);

            Method mGetMembers = BqApiProbe.findMethod(party.getClass(), "getMembers");
            Method mGetStatus = BqApiProbe.findMethod(party.getClass(), "getStatus", UUID.class);
            if (mGetMembers != null) {
                Object rawMembers = mGetMembers.invoke(party);
                if (rawMembers instanceof Iterable) {
                    Set<String> seen = new LinkedHashSet<String>();
                    for (Object item : (Iterable<?>) rawMembers) {
                        if (!(item instanceof UUID)) continue;
                        UUID memberUuid = (UUID) item;
                        if (mGetStatus != null) {
                            try {
                                Object status = mGetStatus.invoke(party, memberUuid);
                                if (status != null && "INVITE".equalsIgnoreCase(String.valueOf(status))) {
                                    continue;
                                }
                            } catch (Throwable t) {
                                if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
                            }
                        }
                        String memberName = resolvePlayerNameFromUuid(memberUuid);
                        if (memberName != null && !memberName.isEmpty() && seen.add(memberName)) {
                            detail.partyMembers.add(memberName);
                        }
                    }
                }
            }
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            if (log != null) {
                log.debug("[ext.quest] Party info lookup skipped: {}", t.getMessage());
            }
        }
    }

    private Method findPropertyMethod(Class<?> cls) {
        if (cls == null) return null;
        if (probe.cPropType != null) {
            Method m = BqApiProbe.findMethod(cls, "getProperty", probe.cPropType);
            if (m != null) return m;
        }
        for (Method m : cls.getMethods()) {
            if ("getProperty".equals(m.getName()) && m.getParameterTypes().length == 1) {
                m.setAccessible(true);
                return m;
            }
        }
        return null;
    }

    private String resolvePlayerNameFromUuid(UUID uuid) {
        if (uuid == null) return "";
        if (probe.nameCacheInstance != null && probe.mNameCacheGetName != null) {
            try {
                Object n = probe.mNameCacheGetName.invoke(probe.nameCacheInstance, uuid);
                if (n != null) {
                    String s = String.valueOf(n).trim();
                    if (!s.isEmpty() && !s.equalsIgnoreCase(uuid.toString())) {
                        return s;
                    }
                }
            } catch (Throwable t) {
                if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            }
        }
        EntityPlayerMP mp = findOnlinePlayer(uuid);
        if (mp != null) {
            return mp.getCommandSenderName();
        }
        MinecraftServer server = MinecraftServer.getServer();
        if (server != null) {
            try {
                if (server.func_152358_ax() != null) {
                    GameProfile gp = server.func_152358_ax().func_152652_a(uuid);
                    if (gp != null && gp.getName() != null && !gp.getName().trim().isEmpty()) {
                        return gp.getName().trim();
                    }
                }
            } catch (Throwable t) {
                if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            }
        }
        return uuid.toString();
    }

    private String collectTaskItemNamesLower(Object quest) {
        if (quest == null) return "";
        List<IdValueEntry> taskEntries = getDbEntries(invokeNoArg(probe.mQuestGetTasks, quest));
        if (taskEntries.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < taskEntries.size(); i++) {
            Object task = taskEntries.get(i).value;
            if (task == null) continue;
            if (probe.cTaskRetrieval != null && probe.cTaskRetrieval.isInstance(task)) {
                List<?> reqItems = readListField(probe.fRetrievalRequiredItems, task);
                for (int j = 0; j < reqItems.size(); j++) {
                    Object bigObj = reqItems.get(j);
                    ItemStack base = extractBaseItemStack(bigObj);
                    if (base == null || base.getItem() == null) continue;
                    int rawMeta = base.getItemDamage();
                    int meta = (rawMeta < 0 || rawMeta == OreDictionary.WILDCARD_VALUE) ? 0 : rawMeta;
                    String reg = getItemRegistryName(base.getItem());
                    String iconKey = "item:" + reg + "@" + meta;
                    String loc = resolveItemDisplayNameReadOnly(base, iconKey, reg);
                    if (!loc.isEmpty()) sb.append(' ').append(loc);
                    try {
                        String en = stripColorCodes(base.getDisplayName());
                        if (!en.isEmpty() && !en.equalsIgnoreCase(loc)) {
                            sb.append(' ').append(en);
                        }
                    } catch (Throwable t) {
                        if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
                    }
                    String ore = readBigStackOreDict(bigObj);
                    if (!ore.isEmpty()) sb.append(' ').append(ore);
                }
            } else if (probe.cTaskFluid != null && probe.cTaskFluid.isInstance(task)) {
                List<?> reqFluids = readListField(probe.fFluidRequiredFluids, task);
                for (int j = 0; j < reqFluids.size(); j++) {
                    Object fObj = reqFluids.get(j);
                    if (!(fObj instanceof FluidStack)) continue;
                    FluidStack fs = (FluidStack) fObj;
                    Fluid fluid = fs.getFluid();
                    if (fluid == null) continue;
                    String fName = fluid.getName();
                    if (fName == null || fName.isEmpty()) continue;
                    String iconKey = "fluid:" + fName;
                    String loc = resolveFluidDisplayNameReadOnly(fs, fluid, iconKey, fName);
                    if (!loc.isEmpty()) sb.append(' ').append(loc);
                    sb.append(' ').append(fName);
                    try {
                        String en = stripColorCodes(fs.getLocalizedName());
                        if (!en.isEmpty() && !en.equalsIgnoreCase(loc)) {
                            sb.append(' ').append(en);
                        }
                    } catch (Throwable t) {
                        if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
                    }
                }
            }
        }
        return sb.toString().toLowerCase(Locale.ROOT);
    }

    private static boolean matchesAllTokens(String haystackLower, String[] tokens) {
        for (int i = 0; i < tokens.length; i++) {
            String tk = tokens[i];
            if (tk != null && !tk.isEmpty() && haystackLower.indexOf(tk) < 0) {
                return false;
            }
        }
        return true;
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
            dto.title = !unloc.isEmpty() ? stripColorCodes(resolveLocalizedText(null, unloc)) : dto.className;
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
            dto.title = !unloc.isEmpty() ? stripColorCodes(resolveLocalizedText(null, unloc)) : dto.className;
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
        int rawMeta = base.getItemDamage();
        int meta = (rawMeta < 0 || rawMeta == OreDictionary.WILDCARD_VALUE) ? 0 : rawMeta;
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
        req.displayName = resolveItemDisplayName(base, iconKey, reg, meta);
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
        if (hasNbt) {
            req.nbtBase64 = serializeNbtCompoundBase64(fs.tag);
        }
        req.displayName = resolveFluidDisplayName(fs, fluid, iconKey, fluidName);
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
            } catch (Throwable t) {
                if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            }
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
                FluidStack fs = new FluidStack(fluid, 1);
                if (in.nbtBase64 != null && !in.nbtBase64.trim().isEmpty()) {
                    NBTTagCompound tag = deserializeNbtCompoundBase64(in.nbtBase64);
                    if (tag != null) {
                        fs.tag = tag;
                    }
                }
                return fs;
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
            } catch (Throwable t) {
                if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            }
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
            } catch (Throwable t) {
                if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            }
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
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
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
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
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
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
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
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
        }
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
        int rawMeta = base.getItemDamage();
        int meta = (rawMeta < 0 || rawMeta == OreDictionary.WILDCARD_VALUE) ? 0 : rawMeta;
        String reg = getItemRegistryName(base.getItem());
        String iconKey = "item:" + reg + "@" + meta;
        if (assets != null && reg != null && !reg.isEmpty() && !"unknown:item".equals(reg)) {
            assets.registerIconDescriptor(iconKey, "item", reg, meta);
            String cachedName = assets.getLocalizedName(iconKey);
            if (cachedName == null || cachedName.trim().isEmpty()) {
                assets.requestLocalizedName(iconKey, "item", reg, meta);
            }
        }
        return iconKey;
    }

    private String resolveItemDisplayName(ItemStack base, String iconKey, String reg, int meta) {
        if (assets != null && reg != null && !reg.isEmpty() && !"unknown:item".equals(reg)) {
            assets.registerIconDescriptor(iconKey, "item", reg, meta);
            String cached = assets.getLocalizedName(iconKey);
            if (cached != null && !cached.trim().isEmpty()) {
                return stripColorCodes(cached);
            }
            assets.requestLocalizedName(iconKey, "item", reg, meta);
        }
        return resolveItemDisplayNameReadOnly(base, iconKey, reg);
    }

    private String resolveItemDisplayNameReadOnly(ItemStack base, String iconKey, String reg) {
        if (assets != null && iconKey != null && !iconKey.isEmpty()) {
            String cached = assets.getLocalizedName(iconKey);
            if (cached != null && !cached.trim().isEmpty()) {
                return stripColorCodes(cached);
            }
        }
        if (assets != null && base != null) {
            String unloc = null;
            try {
                unloc = base.getUnlocalizedName();
            } catch (Throwable t) {
                if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            }
            if (unloc != null && !unloc.trim().isEmpty()) {
                String cleanUnloc = unloc.trim();
                String trDot = assets.translate(cleanUnloc + ".name");
                if (trDot != null && !trDot.trim().isEmpty() && !trDot.equals(cleanUnloc + ".name")) {
                    return stripColorCodes(trDot);
                }
                String trRaw = assets.translate(cleanUnloc);
                if (trRaw != null && !trRaw.trim().isEmpty() && !trRaw.equals(cleanUnloc)) {
                    return stripColorCodes(trRaw);
                }
            }
        }
        String displayName = "";
        if (base != null) {
            try {
                displayName = stripColorCodes(base.getDisplayName());
            } catch (Throwable t) {
                if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            }
        }
        return !displayName.isEmpty() ? displayName : (reg != null ? reg : "");
    }

    private String resolveFluidDisplayName(FluidStack fs, Fluid fluid, String iconKey, String fluidName) {
        if (assets != null && fluidName != null && !fluidName.isEmpty()) {
            assets.registerIconDescriptor(iconKey, "fluid", fluidName, 0);
            String cached = assets.getLocalizedName(iconKey);
            if (cached != null && !cached.trim().isEmpty()) {
                return stripColorCodes(cached);
            }
            assets.requestLocalizedName(iconKey, "fluid", fluidName, 0);
        }
        return resolveFluidDisplayNameReadOnly(fs, fluid, iconKey, fluidName);
    }

    private String resolveFluidDisplayNameReadOnly(FluidStack fs, Fluid fluid, String iconKey, String fluidName) {
        if (assets != null && iconKey != null && !iconKey.isEmpty()) {
            String cached = assets.getLocalizedName(iconKey);
            if (cached != null && !cached.trim().isEmpty()) {
                return stripColorCodes(cached);
            }
        }
        if (assets != null && fluid != null) {
            String unloc = null;
            try {
                unloc = fs != null ? fluid.getUnlocalizedName(fs) : fluid.getUnlocalizedName();
            } catch (Throwable t) {
                if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            }
            if (unloc == null || unloc.trim().isEmpty()) {
                try {
                    unloc = fluid.getUnlocalizedName();
                } catch (Throwable t) {
                    if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
                }
            }
            if (unloc != null && !unloc.trim().isEmpty()) {
                String cleanUnloc = unloc.trim();
                String trDot = assets.translate(cleanUnloc + ".name");
                if (trDot != null && !trDot.trim().isEmpty() && !trDot.equals(cleanUnloc + ".name")) {
                    return stripColorCodes(trDot);
                }
                String trRaw = assets.translate(cleanUnloc);
                if (trRaw != null && !trRaw.trim().isEmpty() && !trRaw.equals(cleanUnloc)) {
                    return stripColorCodes(trRaw);
                }
            }
            if (fluidName != null && !fluidName.isEmpty()) {
                String fluidKey = "fluid." + fluidName;
                String trFluid = assets.translate(fluidKey);
                if (trFluid != null && !trFluid.trim().isEmpty() && !trFluid.equals(fluidKey)) {
                    return stripColorCodes(trFluid);
                }
            }
        }
        String displayName = "";
        try {
            if (fs != null) {
                displayName = stripColorCodes(fs.getLocalizedName());
            } else if (fluid != null) {
                displayName = stripColorCodes(fluid.getLocalizedName());
            }
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
        }
        return !displayName.isEmpty() ? displayName : (fluidName != null ? fluidName : "");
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
            } catch (Throwable t) {
                if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            }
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
            } catch (Throwable t) {
                if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            }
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
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
        }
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
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
        }
        return out;
    }

    private static Object invokeNoArg(Method m, Object target) {
        if (m == null || target == null) return null;
        try {
            return m.invoke(target);
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            return null;
        }
    }

    private static Object invokeProperty(Method mGetProp, Object target, Object propKey) {
        if (mGetProp == null || target == null || propKey == null) return null;
        try {
            return mGetProp.invoke(target, propKey);
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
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
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            return def;
        }
    }

    private static boolean readBoolField(Field f, Object target, boolean def) {
        if (f == null || target == null) return def;
        try {
            return f.getBoolean(target);
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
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
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
        }
        return Collections.emptyList();
    }

    private static int[] readIntArray(Method m, Object target, UUID playerUuid) {
        if (m == null || target == null || playerUuid == null) return null;
        try {
            Object val = m.invoke(target, playerUuid);
            if (val instanceof int[]) {
                return (int[]) val;
            }
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
        }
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
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
        }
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
            } catch (NumberFormatException ignored) {
                // Malformed @meta suffix defaults to metadata 0.
            }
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
            return serializeNbtCompoundBase64(tag);
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            return null;
        }
    }

    private static String serializeNbtCompoundBase64(NBTTagCompound tag) {
        if (tag == null) return null;
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            CompressedStreamTools.writeCompressed(tag, bos);
            return Base64.getEncoder().encodeToString(bos.toByteArray());
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            return null;
        }
    }

    private static NBTTagCompound deserializeNbtCompoundBase64(String b64) {
        if (b64 == null || b64.trim().isEmpty()) return null;
        try {
            byte[] bytes = Base64.getDecoder().decode(b64.trim());
            return CompressedStreamTools.readCompressed(new ByteArrayInputStream(bytes));
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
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
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
        }
        try {
            String name = Item.itemRegistry.getNameForObject(item);
            if (name != null && !name.isEmpty()) return name;
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
        }
        return "unknown:item";
    }

    private String resolveLocalizedText(String uuidKey, String rawText) {
        String raw = rawText != null ? rawText : "";
        // (a) Core's synced zh_CN dictionary by BetterQuesting UUID Base64-URL-no-pad key
        if (assets != null && uuidKey != null && !uuidKey.isEmpty()) {
            String tr = assets.translate(uuidKey);
            if (tr != null && !tr.isEmpty() && !tr.equals(uuidKey)) {
                return tr;
            }
        }
        // (b) Core's synced zh_CN dictionary by raw text if raw BQ string is itself a lang key
        if (assets != null && !raw.isEmpty() && QuestLangKeys.looksLikeLangKey(raw)) {
            String key = raw.trim();
            String tr = assets.translate(key);
            if (tr != null && !tr.isEmpty() && !tr.equals(key)) {
                return tr;
            }
        }
        // (c) StatCollector.translateToLocal(...) only if it actually changes the key
        if (uuidKey != null && !uuidKey.isEmpty()) {
            String tr = translateViaStatCollector(uuidKey);
            if (tr != null) {
                return tr;
            }
        }
        if (!raw.isEmpty()) {
            String tr = translateViaStatCollector(raw.trim());
            if (tr != null) {
                return tr;
            }
        }
        // (d) Raw fallback string from BQ DB
        return raw;
    }

    private String resolveEnglishFallbackName(String uuidKey, String rawText) {
        String raw = rawText != null ? rawText : "";
        if (raw.isEmpty()) return "";
        if (QuestLangKeys.looksLikeLangKey(raw)) {
            String tr = translateViaStatCollector(raw.trim());
            if (tr != null) {
                return stripColorCodes(tr);
            }
            if (uuidKey != null && !uuidKey.isEmpty()) {
                String trUuid = translateViaStatCollector(uuidKey);
                if (trUuid != null) {
                    return stripColorCodes(trUuid);
                }
            }
        }
        return stripColorCodes(raw);
    }

    private static String translateViaStatCollector(String key) {
        if (key == null || key.isEmpty()) return null;
        try {
            if (StatCollector.canTranslate(key)) {
                String tr = StatCollector.translateToLocal(key);
                if (tr != null && !tr.isEmpty() && !tr.equals(key)) {
                    return tr;
                }
            }
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
        }
        return null;
    }

    private static String extractFirstColorCodeWithFallback(String translated, String fallback) {
        String color = extractFirstColorCode(translated);
        return color.isEmpty() ? extractFirstColorCode(fallback) : color;
    }

    public static String encodeUuidBase64Url(UUID uuid) {
        return QuestLangKeys.encodeUuidBase64Url(uuid);
    }

    public static String extractFirstColorCode(String raw) {
        return QuestLangKeys.extractFirstColorCode(raw);
    }

    public static String stripColorCodes(String raw) {
        return QuestLangKeys.stripColorCodes(raw);
    }
}
