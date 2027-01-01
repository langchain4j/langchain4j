package dev.langchain4j.model.mistralai.internal.api;

import static com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL;

import com.fasterxml.jackson.annotation.JsonAutoDetect;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import com.fasterxml.jackson.databind.annotation.JsonPOJOBuilder;
import java.util.List;
import java.util.Objects;
import java.util.StringJoiner;

@JsonInclude(NON_NULL)
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonDeserialize(builder = MistralAiModelCard.MistralAiModelCardBuilder.class)
public class MistralAiModelCard {
    private String id;
    private String object;
    private Integer created;
    private String ownerBy;
    private String root;
    private String parent;
    private List<MistralAiModelPermission> permission;
    private String name;
    private String description;
    private Integer maxContextLength;
    private MistralAiModelCapabilities capabilities;

    @JsonCreator
    private MistralAiModelCard(MistralAiModelCardBuilder builder) {
        this.id = builder.id;
        this.object = builder.object;
        this.created = builder.created;
        this.ownerBy = builder.ownerBy;
        this.root = builder.root;
        this.parent = builder.parent;
        this.permission = builder.permission;
        this.name = builder.name;
        this.description = builder.description;
        this.maxContextLength = builder.maxContextLength;
        this.capabilities = builder.capabilities;
    }

    public String getId() {
        return this.id;
    }

    public String getObject() {
        return this.object;
    }

    public Integer getCreated() {
        return this.created;
    }

    public String getOwnerBy() {
        return this.ownerBy;
    }

    public String getRoot() {
        return this.root;
    }

    public String getParent() {
        return this.parent;
    }

    public List<MistralAiModelPermission> getPermission() {
        return this.permission;
    }

    public String getName() {
        return this.name;
    }

    public String getDescription() {
        return this.description;
    }

    public Integer getMaxContextLength() {
        return this.maxContextLength;
    }

    public MistralAiModelCapabilities getCapabilities() {
        return this.capabilities;
    }

    @Override
    public int hashCode() {
        int hash = 3;
        hash = 83 * hash + Objects.hashCode(this.id);
        hash = 83 * hash + Objects.hashCode(this.object);
        hash = 83 * hash + Objects.hashCode(this.created);
        hash = 83 * hash + Objects.hashCode(this.ownerBy);
        hash = 83 * hash + Objects.hashCode(this.root);
        hash = 83 * hash + Objects.hashCode(this.parent);
        hash = 83 * hash + Objects.hashCode(this.permission);
        hash = 83 * hash + Objects.hashCode(this.name);
        hash = 83 * hash + Objects.hashCode(this.description);
        hash = 83 * hash + Objects.hashCode(this.maxContextLength);
        hash = 83 * hash + Objects.hashCode(this.capabilities);
        return hash;
    }

    @Override
    public boolean equals(Object obj) {
        if (this == obj) return true;
        if (obj == null || getClass() != obj.getClass()) return false;
        final MistralAiModelCard other = (MistralAiModelCard) obj;
        return Objects.equals(this.id, other.id)
                && Objects.equals(this.object, other.object)
                && Objects.equals(this.ownerBy, other.ownerBy)
                && Objects.equals(this.root, other.root)
                && Objects.equals(this.parent, other.parent)
                && Objects.equals(this.created, other.created)
                && Objects.equals(this.permission, other.permission)
                && Objects.equals(this.name, other.name)
                && Objects.equals(this.description, other.description)
                && Objects.equals(this.maxContextLength, other.maxContextLength)
                && Objects.equals(this.capabilities, other.capabilities);
    }

    @Override
    public String toString() {
        return new StringJoiner(", ", "MistralAiModelCard [", "]")
                .add("id=" + this.getId())
                .add("object=" + this.getObject())
                .add("created=" + this.getCreated())
                .add("ownerBy=" + this.getOwnerBy())
                .add("root=" + this.getRoot())
                .add("parent=" + this.getParent())
                .add("permission=" + this.getPermission())
                .add("name=" + this.getName())
                .add("description=" + this.getDescription())
                .add("maxContextLength=" + this.getMaxContextLength())
                .add("capabilities=" + this.getCapabilities())
                .toString();
    }

    public static MistralAiModelCardBuilder builder() {
        return new MistralAiModelCardBuilder();
    }

    @JsonPOJOBuilder(withPrefix = "")
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonAutoDetect(fieldVisibility = JsonAutoDetect.Visibility.ANY)
    public static class MistralAiModelCardBuilder {
        private String id;
        private String object;
        private Integer created;

        @JsonProperty("owned_by")
        private String ownerBy;

        private String root;
        private String parent;
        private List<MistralAiModelPermission> permission;
        private String name;
        private String description;
        private Integer maxContextLength;
        private MistralAiModelCapabilities capabilities;

        private MistralAiModelCardBuilder() {}

        /**
         * @return {@code this}.
         */
        public MistralAiModelCardBuilder id(String id) {
            this.id = id;
            return this;
        }

        /**
         * @return {@code this}.
         */
        public MistralAiModelCardBuilder object(String object) {
            this.object = object;
            return this;
        }

        /**
         * @return {@code this}.
         */
        public MistralAiModelCardBuilder created(Integer created) {
            this.created = created;
            return this;
        }

        /**
         * @return {@code this}.
         */
        public MistralAiModelCardBuilder ownerBy(String ownerBy) {
            this.ownerBy = ownerBy;
            return this;
        }

        /**
         * @return {@code this}.
         */
        public MistralAiModelCardBuilder root(String root) {
            this.root = root;
            return this;
        }

        /**
         * @return {@code this}.
         */
        public MistralAiModelCardBuilder parent(String parent) {
            this.parent = parent;
            return this;
        }

        /**
         * @return {@code this}.
         */
        public MistralAiModelCardBuilder permission(List<MistralAiModelPermission> permission) {
            this.permission = permission;
            return this;
        }

        /**
         * @return {@code this}.
         */
        public MistralAiModelCardBuilder name(String name) {
            this.name = name;
            return this;
        }

        /**
         * @return {@code this}.
         */
        public MistralAiModelCardBuilder description(String description) {
            this.description = description;
            return this;
        }

        /**
         * @return {@code this}.
         */
        public MistralAiModelCardBuilder maxContextLength(Integer maxContextLength) {
            this.maxContextLength = maxContextLength;
            return this;
        }

        /**
         * @return {@code this}.
         */
        public MistralAiModelCardBuilder capabilities(MistralAiModelCapabilities capabilities) {
            this.capabilities = capabilities;
            return this;
        }

        public MistralAiModelCard build() {
            return new MistralAiModelCard(this);
        }
    }
}
