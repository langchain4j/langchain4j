package dev.langchain4j.service.tool.eviction;

/**
 * Tool eviction information
 *
 * Contains information about the tool after eviction, including its recovery status, recovery times, access sequence number, call time, call count, and whether it is effective.
 */
public class ToolEvictionInfo {

    /**
     * Tool name
     *
     * The static tool added when creating the AiServices object
     */
    private String toolName;

    /**
     * Tool recovery status
     *
     * Status parameter used to determine whether the tool has been recovered after eviction
     */
    private Integer recoverStatus;

    /**
     * Tool recovery times
     *
     * The number of times the tool has been recovered after eviction
     */
    private Integer recoverTimes;

    /**
     * Access sequence number
     *
     * The sequence number of accesses to the tool after eviction
     */
    private Long accessSeq;

    /**
     * Tool call time
     */
    private Long callTime;

    /**
     * Tool call count
     */
    private Integer callCount;

    /**
     * Whether the tool call succeeded
     *
     * true if successful, false if failed
     */
    private Boolean callSuccess;

    /**
     * Whether the tool is effective
     *
     * The eviction strategy marks whether the tool has been evicted
     */
    private Boolean effective;

    public String getToolName() {
        return toolName;
    }

    public void setToolName(final String toolName) {
        this.toolName = toolName;
    }

    public Integer getRecoverStatus() {
        return recoverStatus;
    }

    public void setRecoverStatus(final Integer recoverStatus) {
        this.recoverStatus = recoverStatus;
    }

    public Integer getRecoverTimes() {
        return recoverTimes;
    }

    public void setRecoverTimes(final Integer recoverTimes) {
        this.recoverTimes = recoverTimes;
    }

    public Long getAccessSeq() {
        return accessSeq;
    }

    public void setAccessSeq(final Long accessSeq) {
        this.accessSeq = accessSeq;
    }

    public Long getCallTime() {
        return callTime;
    }

    public void setCallTime(final Long callTime) {
        this.callTime = callTime;
    }

    public Integer getCallCount() {
        return callCount;
    }

    public void setCallCount(final Integer callCount) {
        this.callCount = callCount;
    }

    public Boolean getCallSuccess() {
        return callSuccess;
    }

    public void setCallSuccess(final Boolean callSuccess) {
        this.callSuccess = callSuccess;
    }

    public Boolean getEffective() {
        return effective;
    }

    public void setEffective(final Boolean effective) {
        this.effective = effective;
    }
}
