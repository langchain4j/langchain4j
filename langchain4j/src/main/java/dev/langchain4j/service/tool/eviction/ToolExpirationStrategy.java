package dev.langchain4j.service.tool.eviction;

import dev.langchain4j.agent.tool.ToolSpecification;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * ToolExpirationStrategy interface
 *
 * Interface for the tool expiration strategy
 */
public interface ToolExpirationStrategy {

    /**
     * maximum number of tools removed in a single eviction
     */
    int DEFAULT_MAX_EVICT = 3;

    /**
     * upper limit of the number of recorded tools
     */
    int DEFAULT_CAPACITY = 100;

    /**
     * minimum number of tools retained in the tool list
     */
    int DEFAULT_MIN_CAPACITY = 5;

    /**
     * single entry point of the evictor
     *
     * @param allTools            当前完整的工具列表（含每个工具用于淘汰判定的标记参数）
     * @return 处理后的工具列表，可直接作为待展示/待使用的工具集合
     */
    Map<String, ToolEvictionInfo> updateAndEvict(Map<String, ToolEvictionInfo> allTools);

    /**
     * Tool recovery (by tool name)
     */
    boolean recoverToolWithName(String toolName, Map<String, ToolEvictionInfo> toolList);

    /**
     * Tool recovery (full recovery)
     */
    boolean recoverAllTools(Map<String, ToolEvictionInfo> toolList);


    /**
     * Entry point for dynamic tool eviction
     */
    default Map<String, ToolEvictionInfo> updateAndEvictDynamic(
            Map<String, ToolEvictionInfo> dynamicTools, Set<String> evictedToolNames) {
        return dynamicTools;
    }

    /**
     * Filters out tool specifications that have not been evicted
     *
     * @param toolSpecifications 待过滤的工具规格列表
     * @param toolList           淘汰器维护的工具名单（工具名 → 淘汰信息）
     * @return 过滤后仍有效的工具规格列表
     */
    default List<ToolSpecification> filterEvictedTools(
            List<ToolSpecification> toolSpecifications,
            Map<String, ToolEvictionInfo> toolList) {
        return toolSpecifications.stream()
                // 用工具名取 toolList 中的淘汰信息；不存在或 effective=true 则保留，effective=false（已淘汰）则剔除
                .filter(spec -> isEffective(spec.name(), toolList))
                .collect(java.util.stream.Collectors.toList());
    }


    /** Determines whether the tool with the given name is still effective */
    default boolean isEffective(String toolName, Map<String, ToolEvictionInfo> toolList) {
        ToolEvictionInfo info = toolList.get(toolName);
        return info == null || Boolean.TRUE.equals(info.getEffective());
    }
}
