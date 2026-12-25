# ==========================================
# Build stage
# ==========================================
FROM eclipse-temurin:17-jdk-resolute AS build

WORKDIR /build

COPY mvnw ./mvnw
COPY .mvn ./.mvn
COPY pom.xml ./pom.xml

RUN chmod +x ./mvnw

RUN ./mvnw dependency:go-offline

COPY src ./src

RUN ./mvnw clean compile

RUN ./mvnw dependency:copy-dependencies \
    -DoutputDirectory=target/dependency


# ==========================================
# Runtime stage
# Ubuntu 26.04 LTS + Java 17
# ==========================================
FROM eclipse-temurin:17-jdk-resolute

ENV DEBIAN_FRONTEND=noninteractive

WORKDIR /app


# ==========================================
# Enable Ubuntu Universe repository
# ==========================================
RUN apt-get update \
    && apt-get install -y --no-install-recommends \
        software-properties-common \
        ca-certificates \
    && add-apt-repository -y universe \
    && rm -rf /var/lib/apt/lists/*


# ==========================================
# JVM languages and system utilities
# ==========================================
RUN apt-get update \
    && apt-get install -y --no-install-recommends \
        bash \
        curl \
        git \
        groovy \
        kotlin \
        scala \
        jruby \
        nodejs \
        npm \
        unzip \
        zip \
    && rm -rf /var/lib/apt/lists/*


# ==========================================
# Install xyRun
# ==========================================
RUN npm install -g @pixlcore/xyrun


# ==========================================
# Cinematic application
# ==========================================
COPY --from=build /build/target/classes /app/classes
COPY --from=build /build/target/dependency /app/lib

ENV CLASSPATH="/app/classes:/app/lib/*"


# ==========================================
# Verify installed runtimes
# ==========================================
RUN java -version \
    && javac -version \
    && jruby -v \
    && groovy --version \
    && kotlinc -version \
    && scala -version \
    && node --version \
    && npm --version \
    && command -v xyrun


# ==========================================
# Default execution
# ==========================================
CMD ["xyrun"]