package dev.langchain4j.agentic.declarative;

import static java.lang.annotation.ElementType.METHOD;
import static java.lang.annotation.RetentionPolicy.RUNTIME;

import dev.langchain4j.agentic.AgenticServices;
import dev.langchain4j.agentic.planner.AgenticService;
import dev.langchain4j.agentic.scope.AgenticScope;
import dev.langchain4j.agentic.scope.AgenticScopePersister;
import dev.langchain4j.agentic.scope.AgenticScopeStore;
import java.lang.annotation.Retention;
import java.lang.annotation.Target;

/**
 * Marks a method as a supplier of the store where the {@link AgenticScope}s of this
 * agentic system are persisted, in place of the one set globally through {@link AgenticScopePersister}. It is the
 * declarative form of {@link AgenticService#agenticScopeStore(AgenticScopeStore)}.
 * The method must be static on the agent type and return an instance of {@link AgenticScopeStore}, or {@code null} to
 * use the global store. It can only declare parameters resolved through a {@link SupplierParameterResolver}.
 * <p>
 * Example:
 * <pre>
 * {@code
 *     public interface LoanApproval extends AgenticScopeAccess {
 *
 *         AgenticScopeStore STORE = new InMemoryAgenticScopeStore();
 *
 *         @SequenceAgent(outputKey = "decision", subAgents = { RiskScorer.class, HumanReviewer.class })
 *         String approve(@MemoryId String loanId, @V("request") String request);
 *
 *         @AgenticScopeStoreSupplier
 *         static AgenticScopeStore store() {
 *             return STORE;
 *         }
 *     }
 * }
 * </pre>
 * The method is invoked each time the agentic system is created, so it should return a store shared by all of them, as
 * the example does: with a new store each time, a system created again does not find the scopes of the previous one.
 * <p>
 * It applies only to the agents orchestrating other ones: workflows, supervisors and planner agents. The store is used
 * when the agentic system is invoked directly. While it runs as a subagent of another one, it works on the scope of that
 * system, which is persisted in the store of the root agent, and the supplied store is not used.
 * <p>
 * The {@code configurator} of an {@link AgenticServices.AgentConfigurator} is applied after this method, so a store that
 * it sets replaces the supplied one.
 * <p>
 * Like every helper method, it can be an instance method of a helper object of the agent instead of a static method
 * of the agent type: see the "Helper objects" section of the agentic tutorial and
 * {@link AgenticServices.AgentConfigurator}.
 */
@Retention(RUNTIME)
@Target({METHOD})
public @interface AgenticScopeStoreSupplier {}
