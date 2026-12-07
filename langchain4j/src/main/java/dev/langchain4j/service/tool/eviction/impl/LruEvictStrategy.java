package dev.langchain4j.service.tool.eviction.impl;

import dev.langchain4j.service.tool.eviction.ToolEvictionInfo;
import dev.langchain4j.service.tool.eviction.ToolExpirationStrategy;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * A example for introduction how to use LruEvictStrategy class and ToolExpirationStrategy
 *
 * now we can use a simple way (aka LRU eviction strategy) to show how to use ToolExpirationStrategy interface
 */
public class LruEvictStrategy implements ToolExpirationStrategy {


    private final int maxCapacity;
    private final int minCapacity;
    private final int evictCount;

    public LruEvictStrategy() {
        this(DEFAULT_CAPACITY, DEFAULT_MIN_CAPACITY, DEFAULT_MAX_EVICT);
    }

    public LruEvictStrategy(int maxCapacity, int minCapacity, int evictCount) {
        if (maxCapacity <= 0 || minCapacity <= 0 || evictCount < 0) {
            throw new IllegalArgumentException("参数必须大于 0");
        }

        this.maxCapacity = maxCapacity;
        this.minCapacity = minCapacity;
        this.evictCount = Math.min(evictCount, maxCapacity - minCapacity);
    }

    /**
     * entry for invoking LRU eviction strategy
     *
     * concrete usage for LRU eviction strategy you can see it in "lanchain4j-test"
     * @param allTools            当前完整的工具列表（含每个工具用于淘汰判定的标记参数）
     * @return
     */
    @Override
    public Map<String, ToolEvictionInfo> updateAndEvict(final Map<String, ToolEvictionInfo> allTools) {
        return evictByLru(allTools);
    }

    /**
     * core method for LRU eviction strategy
     * @param allTools
     * @return
     */
    private Map<String, ToolEvictionInfo> evictByLru(final Map<String, ToolEvictionInfo> allTools) {
        if (allTools.size() <= maxCapacity || evictCount <= 0) {
            // real capacity lower than maxCapacity, no need to evict any tool
            return allTools;
        }
        // evict the least recently used tools
        // sort by accessSeq, ascending order
        List<String> lruNames = allTools.keySet().stream()
                .sorted(Comparator.comparingLong(name -> allTools.get(name).getAccessSeq()))
                .limit(evictCount)
                .collect(Collectors.toList());
        for (String name : lruNames) {
            allTools.get(name).setEffective(false);
        }
        return allTools;
    }

    /**
     * recover a evicted tool by name after eviction
     * @param toolName
     * @param toolList
     * @return
     */
    @Override
    public boolean recoverToolWithName(final String toolName, final Map<String, ToolEvictionInfo> toolList) {
        ToolEvictionInfo info = toolList.get(toolName);
        if (info != null && info.getRecoverStatus() == 0) {
            info.setRecoverStatus(1);
            info.setRecoverTimes(info.getRecoverTimes() + 1);
            return true;
        }
        else {
            return false;
        }
    }

    /**
     * recover all evicted tools after eviction
     * @param toolList
     * @return
     */
    @Override
    public boolean recoverAllTools(final Map<String, ToolEvictionInfo> toolList) {
        for (ToolEvictionInfo info : toolList.values()) {
            info.setRecoverStatus(0);
            info.setRecoverTimes(info.getRecoverTimes() + 1);
        }
        return true;
    }
}
