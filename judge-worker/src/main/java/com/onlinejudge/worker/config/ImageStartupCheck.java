package com.onlinejudge.worker.config;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.exception.NotFoundException;
import com.onlinejudge.worker.config.LanguageRegistry.LanguageSpec;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

@Component
public class ImageStartupCheck implements ApplicationRunner {

    private final DockerClient docker;
    private final LanguageRegistry registry;

    public ImageStartupCheck(DockerClient docker, LanguageRegistry registry) {
        this.docker = docker;
        this.registry = registry;
    }

    @Override
    public void run(ApplicationArguments args) {
        for (LanguageSpec spec : registry.getLanguages().values()) {
            try {
                docker.inspectImageCmd(spec.image()).exec();
            } catch (NotFoundException e) {
                throw new IllegalStateException("language image missing: " + spec.image()
                        + " — run scripts/build-judge-images.sh");
            }
        }
    }
}
