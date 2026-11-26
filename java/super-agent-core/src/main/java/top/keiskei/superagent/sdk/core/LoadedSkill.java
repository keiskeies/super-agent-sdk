package top.keiskei.superagent.sdk.core;

import java.util.List;
import java.util.Objects;

public record LoadedSkill(SkillDefinition definition, String body, List<SkillReference> references,
                         List<String> referencePaths) {
    public LoadedSkill(SkillDefinition definition, String body) {
        this(definition, body, List.of(), List.of());
    }

    public LoadedSkill(SkillDefinition definition, String body, List<SkillReference> references) {
        this(definition, body, references,
                references == null ? List.of() : references.stream().map(SkillReference::path).toList());
    }

    public LoadedSkill {
        definition = Objects.requireNonNull(definition, "definition");
        body = Objects.requireNonNull(body, "body");
        references = references == null ? List.of() : List.copyOf(references);
        referencePaths = referencePaths == null ? List.of() : List.copyOf(referencePaths);
    }
}
