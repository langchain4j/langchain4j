package dev.langchain4j.store.memory.chat.tablestore;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.alicloud.openservices.tablestore.SyncClient;
import com.alicloud.openservices.tablestore.model.Column;
import com.alicloud.openservices.tablestore.model.CreateTableRequest;
import com.alicloud.openservices.tablestore.model.GetRangeRequest;
import com.alicloud.openservices.tablestore.model.GetRangeResponse;
import com.alicloud.openservices.tablestore.model.ListTableResponse;
import com.alicloud.openservices.tablestore.model.PrimaryKeyColumn;
import com.alicloud.openservices.tablestore.model.PrimaryKeySchema;
import com.alicloud.openservices.tablestore.model.PutRowRequest;
import com.alicloud.openservices.tablestore.model.RowPutChange;
import dev.langchain4j.data.message.UserMessage;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class TablestoreChatMemoryStoreBuilderTest {

    private final SyncClient client = mock(SyncClient.class);

    @Test
    void builder_should_apply_defaults() {
        TablestoreChatMemoryStore store =
                TablestoreChatMemoryStore.builder().client(client).build();

        assertThat(createdTable(store)).containsExactly("langchain4j_chat_memory_store_ots_v1", "memory_id", "seq_no");
        assertThat(writtenRow(store)).containsExactly("langchain4j_chat_memory_store_ots_v1", "memory_id", "seq_no", "chat_message");
    }

    @Test
    void builder_should_give_the_same_defaults_as_the_constructor() {
        TablestoreChatMemoryStore built =
                TablestoreChatMemoryStore.builder().client(client).build();
        List<String> builtRow = writtenRow(built);

        SyncClient otherClient = mock(SyncClient.class);
        TablestoreChatMemoryStore constructed = new TablestoreChatMemoryStore(otherClient);
        List<String> constructedRow = writtenRow(constructed, otherClient);

        assertThat(builtRow).isEqualTo(constructedRow);
    }

    @Test
    void builder_should_apply_explicit_values() {
        TablestoreChatMemoryStore store = TablestoreChatMemoryStore.builder()
                .client(client)
                .tableName("chat")
                .memoryIdPkName("session")
                .sequencePkName("position")
                .chatMessageFieldName("message")
                .build();

        assertThat(createdTable(store)).containsExactly("chat", "session", "position");
        assertThat(writtenRow(store)).containsExactly("chat", "session", "position", "message");
    }

    @Test
    void builder_should_fail_without_client() {
        assertThatThrownBy(() -> TablestoreChatMemoryStore.builder().build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("client cannot be null");
    }

    /** Table name and primary key names of the table that {@code init()} creates. */
    private List<String> createdTable(TablestoreChatMemoryStore store) {
        ListTableResponse noTables = mock(ListTableResponse.class);
        when(noTables.getTableNames()).thenReturn(List.of());
        when(client.listTable()).thenReturn(noTables);

        store.init();

        ArgumentCaptor<CreateTableRequest> request = ArgumentCaptor.forClass(CreateTableRequest.class);
        verify(client).createTable(request.capture());
        List<String> names = new ArrayList<>();
        names.add(request.getValue().getTableMeta().getTableName());
        request.getValue().getTableMeta().getPrimaryKeyList().stream()
                .map(PrimaryKeySchema::getName)
                .forEach(names::add);
        return names;
    }

    private List<String> writtenRow(TablestoreChatMemoryStore store) {
        return writtenRow(store, client);
    }

    /** Table name, primary key names and column names of the row that {@code updateMessages()} writes. */
    private static List<String> writtenRow(TablestoreChatMemoryStore store, SyncClient client) {
        GetRangeResponse noRows = mock(GetRangeResponse.class);
        when(noRows.getRows()).thenReturn(List.of());
        when(client.getRange(any(GetRangeRequest.class))).thenReturn(noRows);

        store.updateMessages("memory", List.of(UserMessage.from("Hello")));

        ArgumentCaptor<PutRowRequest> request = ArgumentCaptor.forClass(PutRowRequest.class);
        verify(client).putRow(request.capture());
        RowPutChange row = request.getValue().getRowChange();
        List<String> names = new ArrayList<>();
        names.add(row.getTableName());
        Arrays.stream(row.getPrimaryKey().getPrimaryKeyColumns())
                .map(PrimaryKeyColumn::getName)
                .forEach(names::add);
        row.getColumnsToPut().stream().map(Column::getName).forEach(names::add);
        return names;
    }
}
