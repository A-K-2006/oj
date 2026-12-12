package com.onlinejudge.worker.config;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import com.onlinejudge.common.domain.Language;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

@Component
@ConfigurationProperties(prefix = "judge")
public class LanguageRegistry {

    private Map<String, LanguageSpec> languages = new HashMap<>();

    public Map<String, LanguageSpec> getLanguages() {
        return languages;
    }

    public void setLanguages(Map<String, LanguageSpec> languages) {
        this.languages = languages;
    }

    public LanguageSpec spec(Language language) {
        LanguageSpec spec = languages.get(language.name());
        if (spec == null) {
            throw new IllegalStateException("no language registry entry for " + language);
        }
        return spec;
    }

    public record LanguageSpec(
            String image,
            String sourceFile,
            String compileCmd,
            List<String> artifacts,
            String runCmd,
            double timeMultiplier,
            double memoryMultiplier) {
    }
}
