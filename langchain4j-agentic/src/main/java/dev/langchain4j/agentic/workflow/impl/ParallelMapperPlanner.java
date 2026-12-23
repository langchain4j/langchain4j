package dev.langchain4j.agentic.workflow.impl;

import static dev.langchain4j.agentic.internal.AgentUtil.hasSuspendedResponses;

import dev.langchain4j.agentic.internal.AgentExecutor;
import dev.langchain4j.agentic.internal.MapperAgentInvoker;
import dev.langchain4j.agentic.planner.Action;
import dev.langchain4j.agentic.planner.AgentInstance;
import dev.langchain4j.agentic.planner.AgenticSystemTopology;
import dev.langchain4j.agentic.planner.InitPlanningContext;
import dev.langchain4j.agentic.planner.Planner;
import dev.langchain4j.agentic.planner.PlanningContext;
import dev.langchain4j.agentic.scope.AgenticScope;
import dev.langchain4j.agentic.scope.AgenticSystemSuspendedException;
import java.lang.reflect.Array;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

public class ParallelMapperPlanner implements Planner {

    private final String itemsProvider;
    private final boolean isArrayResult;
    private final Class<?> arrayClass;

    private AgentExecutor subagent;
    private String mapperName;
    private String mapperAgentId;
    private String outputKey;
    private List<String> instanceOutputKeys;
    private int itemCount;
    private final AtomicInteger completedCount = new AtomicInteger();
    // how many items the call that this planner resumes was mapping, when some of its instances had completed
    private Integer resumedItemCount;

    private static final String COMPLETED_INSTANCES_KEY = "completedInstances";
    private static final String ITEMS_KEY = "items";

    public ParallelMapperPlanner(String itemsProvider, boolean isArrayResult, Class<? extends Object[]> arrayclass) {
        this(itemsProvider, isArrayResult ? arrayclass : null);
    }

    /**
     * @param itemsProvider the name of the state holding the items to map
     * @param arrayClass the type of the array to return the results in, which can be an array of a primitive type,
     *        like {@code int[]}, or {@code null} to return them in a list
     */
    public ParallelMapperPlanner(String itemsProvider, Class<?> arrayClass) {
        this.itemsProvider = itemsProvider;
        this.isArrayResult = arrayClass != null;
        this.arrayClass = arrayClass;
    }

    @Override
    public void init(InitPlanningContext initPlanningContext) {
        this.subagent = (AgentExecutor) initPlanningContext.subagents().get(0);
        this.mapperName = initPlanningContext.plannerAgent().name();
        this.mapperAgentId = initPlanningContext.plannerAgent().agentId();
        this.outputKey = initPlanningContext.plannerAgent().outputKey();
    }

    @Override
    public Action firstAction(PlanningContext planningContext) {
        Object collectionObj = planningContext.agenticScope().readState(itemsProvider);
        if (collectionObj == null) {
            return done();
        }

        List<?> items = collectItems(collectionObj);
        if (resumedItemCount != null && resumedItemCount != items.size()) {
            // the results of the instances that completed belong to the items of that call, by their position
            throw new IllegalStateException("The parallel mapper '" + mapperName + "' cannot go on with "
                    + items.size() + " items from where its call was interrupted or suspended: that call was"
                    + " mapping " + resumedItemCount + " items, and the results of the ones it had mapped are kept"
                    + " by their position. This call fails, and the next one maps its items from the first one.");
        }

        if (items.isEmpty()) {
            return doneWithResults(planningContext, List.of());
        }

        this.itemCount = items.size();

        List<AgentInstance> instances = new ArrayList<>(items.size());
        for (int i = 0; i < items.size(); i++) {
            Object item = items.get(i);
            MapperAgentInvoker instanceInvoker =
                    new MapperAgentInvoker(subagent.agentInvoker(), item, i, mapperAgentId);
            instances.add(new AgentExecutor(instanceInvoker, subagent.agent()));
        }
        this.instanceOutputKeys =
                instances.stream().map(AgentInstance::outputKey).toList();

        if (completedCount.get() >= itemCount) {
            // resumed once all the instances had completed, while the result of one of them was still awaited
            return collectResults(planningContext);
        }
        return call(instances);
    }

    private List<?> collectItems(Object collectionObj) {
        List<?> items;
        if (collectionObj instanceof List<?> list) {
            items = list;
        } else if (collectionObj instanceof Collection<?> collection) {
            items = new ArrayList<>(collection);
        } else if (collectionObj.getClass().isArray()) {
            // read through reflection, since an array of a primitive type, like int[], is not an Object[]
            int length = Array.getLength(collectionObj);
            List<Object> elements = new ArrayList<>(length);
            for (int i = 0; i < length; i++) {
                elements.add(Array.get(collectionObj, i));
            }
            items = elements;
        } else {
            throw new IllegalArgumentException(
                    "The value for itemsProvider '" + itemsProvider + "' must be a Collection or array, but was: "
                            + collectionObj.getClass().getName());
        }
        return items;
    }

    @Override
    public Action nextAction(PlanningContext planningContext) {
        return completedCount.incrementAndGet() >= itemCount ? collectResults(planningContext) : done();
    }

    /**
     * Collects the results of the instances, which all completed. The result of an instance can be a response that
     * is still to be completed, like the question of a human-in-the-loop step that is not answered yet: the mapper
     * then suspends, and collects the results when it is resumed, once the answers are there. The results are left
     * in the scope until they have all been read, so that none of them is lost when one is still awaited.
     */
    private Action collectResults(PlanningContext planningContext) {
        AgenticScope agenticScope = planningContext.agenticScope();
        if (hasSuspendedResponses(agenticScope)) {
            return suspend();
        }
        List<Object> results = new ArrayList<>(itemCount);
        try {
            for (String instanceOutputKey : instanceOutputKeys) {
                results.add(agenticScope.readState(instanceOutputKey));
            }
        } catch (AgenticSystemSuspendedException e) {
            // an instance running asynchronously left its question while its result was read
            return suspend();
        }
        instanceOutputKeys.forEach(instanceOutputKey -> agenticScope.writeState(instanceOutputKey, null));
        return doneWithResults(planningContext, results);
    }

    /**
     * The number of instances that completed, without which a resumed planner, which is only notified of the
     * instances that had not completed yet, would never count up to the number of items and build its result. When
     * they all completed, the planner was waiting for the result of one of them, and collects them when resumed.
     * The number of items goes with it: the results are paired with the items by position, so the call that
     * resumes the mapper cannot be given another number of them.
     */
    @Override
    public Map<String, Object> executionState() {
        int completed = completedCount.get();
        return completed == 0 ? Map.of() : Map.of(COMPLETED_INSTANCES_KEY, completed, ITEMS_KEY, itemCount);
    }

    @Override
    public void restoreExecutionState(Map<String, Object> state) {
        if (state.get(COMPLETED_INSTANCES_KEY) instanceof Number completed) {
            completedCount.set(completed.intValue());
        }
        if (state.get(ITEMS_KEY) instanceof Number items) {
            resumedItemCount = items.intValue();
        }
    }

    private Action doneWithResults(PlanningContext planningContext, List<Object> results) {
        Object result = isArrayResult ? toArray(results) : results;
        if (outputKey != null && !outputKey.isBlank()) {
            planningContext.agenticScope().writeState(outputKey, result);
        }
        return done(result);
    }

    private Object toArray(List<Object> results) {
        // filled through reflection, which unboxes each result when the array is of a primitive type, like int[]
        Object array = Array.newInstance(arrayClass.getComponentType(), results.size());
        for (int i = 0; i < results.size(); i++) {
            Object result = results.get(i);
            // a null result keeps the default value of the component type: 0 or false for a primitive, null otherwise
            if (result != null) {
                Array.set(array, i, result);
            }
        }
        return array;
    }

    @Override
    public AgenticSystemTopology topology() {
        return AgenticSystemTopology.PARALLEL;
    }
}
