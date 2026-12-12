FROM eclipse-temurin:17-jdk-jammy
RUN apt-get update \
    && apt-get install -y --no-install-recommends time \
    && rm -rf /var/lib/apt/lists/*
ENV HOME=/work
WORKDIR /work
RUN chmod 1777 /work
