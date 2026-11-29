# 현물 추세추종 봇 이미지. amd64 / arm64(오라클 무료 Ampere) 모두 지원하는 공식 이미지를 씁니다.
# 빌드할 때 단위 테스트도 함께 돌려, 테스트가 실패하면 이미지가 만들어지지 않습니다.
FROM eclipse-temurin:21-jdk AS build
WORKDIR /src
COPY gradlew build.gradle ./
COPY gradle ./gradle
RUN chmod +x gradlew && ./gradlew --no-daemon dependencies > /dev/null
COPY src ./src
# settings.gradle 이 없어 jar 이름이 폴더 이름을 따르므로, 실행 jar(-plain 이 아닌 것)를 고정 이름으로 복사합니다.
RUN ./gradlew --no-daemon test bootJar \
    && find build/libs -name '*.jar' ! -name '*-plain.jar' -exec cp {} /src/app.jar \;

FROM eclipse-temurin:21-jre
WORKDIR /app
RUN useradd --system --uid 10001 biner && mkdir -p /app/logs && chown biner /app/logs
COPY --from=build /src/app.jar /app/app.jar
USER biner
ENTRYPOINT ["java", "-Xmx512m", "-jar", "/app/app.jar"]
