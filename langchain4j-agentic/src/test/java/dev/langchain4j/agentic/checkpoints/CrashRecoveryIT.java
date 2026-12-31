package dev.langchain4j.agentic.checkpoints;

import static dev.langchain4j.agentic.Models.baseModel;
import static dev.langchain4j.agentic.Models.plannerModel;
import static dev.langchain4j.agentic.checkpoints.CheckpointITSupport.agentsOf;
import static dev.langchain4j.agentic.checkpoints.CheckpointITSupport.conversationOf;
import static dev.langchain4j.agentic.checkpoints.CheckpointITSupport.described;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agentic.Agent;
import dev.langchain4j.agentic.AgenticServices;
import dev.langchain4j.agentic.Agents.CreativeWriter;
import dev.langchain4j.agentic.Agents.StyleEditor;
import dev.langchain4j.agentic.Agents.StyleScorer;
import dev.langchain4j.agentic.UntypedAgent;
import dev.langchain4j.agentic.checkpoints.CheckpointITSupport.CrashingStore;
import dev.langchain4j.agentic.checkpoints.CheckpointITSupport.RecordedRequests;
import dev.langchain4j.agentic.observability.AgentMonitor;
import dev.langchain4j.agentic.scope.AgenticScopeAccess;
import dev.langchain4j.agentic.scope.AgenticScopeCheckpoint.Event;
import dev.langchain4j.agentic.scope.AgenticScopeStore;
import dev.langchain4j.agentic.supervisor.SupervisorResponseStrategy;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.SystemMessage;
import dev.langchain4j.service.UserMessage;
import dev.langchain4j.service.V;
import dev.langchain4j.service.tool.ToolArgumentsErrorHandler;
import dev.langchain4j.service.tool.ToolExecutionErrorHandler;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/**
 * Crash recovery: the JVM of an agentic system stops in the middle of a call, and another instance of the system,
 * on the same store, is invoked with the same request. It goes on from the last step that was saved, so what was
 * done before the crash is not done twice.
 */
@EnabledIfEnvironmentVariable(named = "OPENAI_API_KEY", matches = ".+")
class CrashRecoveryIT {

    static class Bank {

        private final Map<String, Double> accounts = new ConcurrentHashMap<>();
        final AtomicInteger withdrawals = new AtomicInteger();
        final AtomicInteger credits = new AtomicInteger();

        void createAccount(String user, double balance) {
            accounts.put(user, balance);
        }

        double balance(String user) {
            return accounts.get(user);
        }

        @Tool("Withdraw the given amount of USD from the account of the given user and return the new balance")
        Double withdraw(
                @P(name = "user", description = "user name") String user,
                @P(name = "amount", description = "amount") Double amount) {
            withdrawals.incrementAndGet();
            return accounts.merge(user, -amount, Double::sum);
        }

        @Tool("Credit the given amount of USD to the account of the given user and return the new balance")
        Double credit(
                @P(name = "user", description = "user name") String user,
                @P(name = "amount", description = "amount") Double amount) {
            credits.incrementAndGet();
            return accounts.merge(user, amount, Double::sum);
        }
    }

    public interface WithdrawAgent {

        @SystemMessage("You are a banker that can only withdraw US dollars (USD) from a user account.")
        @UserMessage("Withdraw {{amountInUSD}} USD from {{withdrawUser}}'s account and return the new balance.")
        @Agent("A banker that withdraws USD from an account")
        String withdraw(@V("withdrawUser") String withdrawUser, @V("amountInUSD") Double amountInUSD);
    }

    public interface CreditAgent {

        @SystemMessage("You are a banker that can only credit US dollars (USD) to a user account.")
        @UserMessage("Credit {{amountInUSD}} USD to {{creditUser}}'s account and return the new balance.")
        @Agent("A banker that credits USD to an account")
        String credit(@V("creditUser") String creditUser, @V("amountInUSD") Double amountInUSD);
    }

    public interface BankSupervisor extends AgenticScopeAccess {

        @Agent
        String invoke(@MemoryId String memoryId, @V("request") String request);
    }

    private static BankSupervisor bankSupervisor(
            Bank bank, ChatModel plannerModel, AgenticScopeStore store, AgentMonitor monitor) {
        WithdrawAgent withdrawAgent = AgenticServices.agentBuilder(WithdrawAgent.class)
                .chatModel(baseModel())
                .name("withdraw")
                .tools(bank)
                .toolArgumentsErrorHandler(ToolArgumentsErrorHandler.sendExceptionMessageToLlm())
                .toolExecutionErrorHandler(ToolExecutionErrorHandler.failInvocationUnlessVisibleToLlm())
                .build();
        CreditAgent creditAgent = AgenticServices.agentBuilder(CreditAgent.class)
                .chatModel(baseModel())
                .name("credit")
                .tools(bank)
                .toolArgumentsErrorHandler(ToolArgumentsErrorHandler.sendExceptionMessageToLlm())
                .toolExecutionErrorHandler(ToolExecutionErrorHandler.failInvocationUnlessVisibleToLlm())
                .build();
        return AgenticServices.supervisorBuilder(BankSupervisor.class)
                .chatModel(plannerModel)
                .responseStrategy(SupervisorResponseStrategy.SUMMARY)
                .subAgents(withdrawAgent, creditAgent)
                .agenticScopeStore(store)
                .listener(monitor)
                .build();
    }

    @Test
    void supervisor_resumed_after_a_crash_does_not_move_the_money_twice() {
        Bank bank = new Bank();
        bank.createAccount("Mario", 1000.0);
        bank.createAccount("Georgios", 1000.0);
        String request = "Transfer 100 USD from Mario's account to Georgios' one";

        // the JVM stops right after the first of the two bankers completed and that step was saved
        CrashingStore store =
                new CrashingStore((checkpoint, previous) -> checkpoint.event() == Event.AGENT_COMPLETED);
        BankSupervisor crashing = bankSupervisor(bank, plannerModel(), store, new AgentMonitor());

        assertThatThrownBy(() -> crashing.invoke("transfer-1", request)).hasStackTraceContaining("simulated crash");

        assertThat(store.crashed()).isTrue();
        assertThat(bank.withdrawals.get() + bank.credits.get()).isEqualTo(1);
        String doneBeforeTheCrash = bank.withdrawals.get() == 1 ? "withdraw" : "credit";
        System.out.println("Done before the crash: " + doneBeforeTheCrash);

        // another instance of the supervisor, on what the store had when the JVM stopped
        RecordedRequests plannerRequests = new RecordedRequests();
        ChatModel plannerModel = plannerModel(plannerRequests);
        AgentMonitor monitor = new AgentMonitor();
        BankSupervisor restarted = bankSupervisor(bank, plannerModel, store.survivor(), monitor);

        String answer = restarted.invoke("transfer-1", request);
        System.out.println("Answer after the recovery: " + answer);

        // the transfer is complete, and each of its two parts happened once
        assertThat(bank.withdrawals.get()).isEqualTo(1);
        assertThat(bank.credits.get()).isEqualTo(1);
        assertThat(bank.balance("Mario")).isEqualTo(900.0);
        assertThat(bank.balance("Georgios")).isEqualTo(1100.0);
        List<String> agentsAfterTheCrash = agentsOf(monitor.successfulExecutionsFor("transfer-1").get(0));
        assertThat(agentsAfterTheCrash)
                .contains(doneBeforeTheCrash.equals("withdraw") ? "credit" : "withdraw")
                .doesNotContain(doneBeforeTheCrash);

        // the planner agent of the new instance started from the conversation saved before the crash
        assertThat(plannerRequests.requests()).isNotEmpty();
        assertThat(plannerRequests.requests().get(0).messages()).anyMatch(message -> message instanceof AiMessage);
        System.out.println("First request of the planner agent after the crash:\n"
                + conversationOf(plannerRequests.requests().get(0)));
        System.out.println("History: "
                + described(restarted.getAgenticScope("transfer-1").history()));
    }

    public interface StyledWriter extends AgenticScopeAccess {

        @Agent
        String writeStoryWithStyle(@MemoryId String memoryId, @V("topic") String topic, @V("style") String style);
    }

    private static StyledWriter styledWriter(AgenticScopeStore store, AgentMonitor monitor) {
        CreativeWriter writer = AgenticServices.agentBuilder(CreativeWriter.class)
                .chatModel(baseModel())
                .name("writer")
                .outputKey("story")
                .build();
        StyleScorer scorer = AgenticServices.agentBuilder(StyleScorer.class)
                .chatModel(baseModel())
                .name("scorer")
                .outputKey("score")
                .build();
        StyleEditor editor = AgenticServices.agentBuilder(StyleEditor.class)
                .chatModel(baseModel())
                .name("editor")
                .outputKey("story")
                .build();
        // two full iterations, whatever the score, so that the second one is always reached
        UntypedAgent review = AgenticServices.loopBuilder()
                .subAgents(scorer, editor)
                .maxIterations(2)
                .exitCondition(scope -> false)
                .build();
        return AgenticServices.sequenceBuilder(StyledWriter.class)
                .subAgents(writer, review)
                .outputKey("story")
                .agenticScopeStore(store)
                .listener(monitor)
                .build();
    }

    @Test
    void workflow_resumed_after_a_crash_inside_a_nested_loop_goes_on_inside_it() {
        // the JVM stops in the second iteration of the review, right after the story was scored again
        CrashingStore store = new CrashingStore((checkpoint, previous) -> "scorer".equals(checkpoint.agentName())
                && previous.stream().anyMatch(earlier -> "scorer".equals(earlier.agentName())));
        StyledWriter crashing = styledWriter(store, new AgentMonitor());

        assertThatThrownBy(() -> crashing.writeStoryWithStyle("story-1", "dragons and wizards", "comedy"))
                .hasStackTraceContaining("simulated crash");
        assertThat(store.crashed()).isTrue();
        System.out.println("Saved before the crash: "
                + described(store.survivor().checkpoints(store.survivor().getAllKeys().iterator().next())));

        AgentMonitor monitor = new AgentMonitor();
        StyledWriter restarted = styledWriter(store.survivor(), monitor);

        String story = restarted.writeStoryWithStyle("story-1", "dragons and wizards", "comedy");
        System.out.println("Story after the recovery: " + story);

        // only the editor of the second iteration was left to run
        assertThat(story).isNotBlank();
        List<String> agentsAfterTheCrash = agentsOf(monitor.successfulExecutionsFor("story-1").get(0));
        assertThat(agentsAfterTheCrash).doesNotContain("writer", "scorer");
        assertThat(agentsAfterTheCrash).filteredOn("editor"::equals).hasSize(1);
        System.out.println("History: "
                + described(restarted.getAgenticScope("story-1").history()));
    }
}
