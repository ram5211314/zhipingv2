FROM node:22-bookworm-slim AS ui
WORKDIR /src/web
COPY web/package*.json ./
RUN npm ci --no-audit --no-fund
COPY web/ ./
RUN npm run build

FROM maven:3.9-eclipse-temurin-21 AS maven-base
COPY deploy/maven-central.xml /opt/maven-central.xml

FROM maven-base AS server-build
WORKDIR /src/server
COPY server/ ./
COPY ai/skill-aliases.json /src/ai/skill-aliases.json
RUN --mount=type=cache,id=zhiping-maven,target=/root/.m2/repository,sharing=locked \
    mvn -s /opt/maven-central.xml -B -ntp -DskipTests package || mvn -B -ntp -DskipTests package

FROM maven-base AS analytics-build
WORKDIR /src/analytics
COPY analytics/ ./
COPY discovery/src/ /src/discovery/src/
COPY server/src/main/java/cn/zhiping/analytics/core/ /src/server/src/main/java/cn/zhiping/analytics/core/
RUN --mount=type=cache,id=zhiping-maven,target=/root/.m2/repository,sharing=locked \
    mvn -s /opt/maven-central.xml -B -ntp -DskipTests package || mvn -B -ntp -DskipTests package

FROM maven-base AS notifications-build
WORKDIR /src/notifications
COPY notifications/ ./
COPY discovery/src/ /src/discovery/src/
RUN --mount=type=cache,id=zhiping-maven,target=/root/.m2/repository,sharing=locked \
    mvn -s /opt/maven-central.xml -B -ntp -DskipTests package || mvn -B -ntp -DskipTests package

FROM maven-base AS users-build
WORKDIR /src/users
COPY users/ ./
COPY discovery/src/ /src/discovery/src/
RUN --mount=type=cache,id=zhiping-maven,target=/root/.m2/repository,sharing=locked \
    mvn -s /opt/maven-central.xml -B -ntp -DskipTests package || mvn -B -ntp -DskipTests package

FROM maven-base AS companies-build
WORKDIR /src/companies
COPY companies/ ./
COPY discovery/src/ /src/discovery/src/
RUN --mount=type=cache,id=zhiping-maven,target=/root/.m2/repository,sharing=locked \
    mvn -s /opt/maven-central.xml -B -ntp -DskipTests package || mvn -B -ntp -DskipTests package

FROM maven-base AS jobs-build
WORKDIR /src/jobs
COPY jobs/ ./
COPY discovery/src/ /src/discovery/src/
COPY server/src/main/java/cn/zhiping/jobs/core/ /src/server/src/main/java/cn/zhiping/jobs/core/
RUN --mount=type=cache,id=zhiping-maven,target=/root/.m2/repository,sharing=locked \
    mvn -s /opt/maven-central.xml -B -ntp -DskipTests package || mvn -B -ntp -DskipTests package

FROM maven-base AS resumes-build
WORKDIR /src/resumes
COPY resumes/ ./
COPY discovery/src/ /src/discovery/src/
COPY server/src/main/java/cn/zhiping/resumes/core/ /src/server/src/main/java/cn/zhiping/resumes/core/
RUN --mount=type=cache,id=zhiping-maven,target=/root/.m2/repository,sharing=locked \
    mvn -s /opt/maven-central.xml -B -ntp -DskipTests package || mvn -B -ntp -DskipTests package

FROM maven-base AS applications-build
WORKDIR /src/applications
COPY applications/ ./
COPY discovery/src/ /src/discovery/src/
COPY server/src/main/java/cn/zhiping/applications/core/ /src/server/src/main/java/cn/zhiping/applications/core/
RUN --mount=type=cache,id=zhiping-maven,target=/root/.m2/repository,sharing=locked \
    mvn -s /opt/maven-central.xml -B -ntp -DskipTests package || mvn -B -ntp -DskipTests package

FROM maven-base AS fairs-build
WORKDIR /src/fairs
COPY fairs/ ./
COPY discovery/src/ /src/discovery/src/
COPY server/src/main/java/cn/zhiping/fairs/core/ /src/server/src/main/java/cn/zhiping/fairs/core/
RUN --mount=type=cache,id=zhiping-maven,target=/root/.m2/repository,sharing=locked \
    mvn -s /opt/maven-central.xml -B -ntp -DskipTests package || mvn -B -ntp -DskipTests package

FROM maven-base AS gateway-build
WORKDIR /src/gateway
COPY gateway/ ./
COPY --from=ui /src/web/dist/ /src/web/dist/
RUN --mount=type=cache,id=zhiping-maven,target=/root/.m2/repository,sharing=locked \
    mvn -s /opt/maven-central.xml -B -ntp -DskipTests package || mvn -B -ntp -DskipTests package

FROM eclipse-temurin:21-jre-jammy AS java-base
RUN apt-get update && apt-get install -y --no-install-recommends curl && rm -rf /var/lib/apt/lists/*
WORKDIR /app
USER 10001:10001
ENTRYPOINT ["java", "-jar", "/app/app.jar"]

FROM java-base AS server
COPY --from=server-build /src/server/target/zhiping-*.jar /app/app.jar
EXPOSE 8080

FROM java-base AS analytics
COPY --from=analytics-build /src/analytics/target/analytics-service-*.jar /app/app.jar
EXPOSE 8092

FROM java-base AS notifications
COPY --from=notifications-build /src/notifications/target/notifications-service-*.jar /app/app.jar
EXPOSE 8093

FROM java-base AS users
COPY --from=users-build /src/users/target/users-service-*.jar /app/app.jar
EXPOSE 8094

FROM java-base AS companies
COPY --from=companies-build /src/companies/target/companies-service-*.jar /app/app.jar
EXPOSE 8095

FROM java-base AS jobs
COPY --from=jobs-build /src/jobs/target/jobs-service-*.jar /app/app.jar
EXPOSE 8096

FROM java-base AS resumes
COPY --from=resumes-build /src/resumes/target/resumes-service-*.jar /app/app.jar
EXPOSE 8097

FROM java-base AS applications
COPY --from=applications-build /src/applications/target/applications-service-*.jar /app/app.jar
EXPOSE 8098

FROM java-base AS fairs
COPY --from=fairs-build /src/fairs/target/fairs-service-*.jar /app/app.jar
EXPOSE 8099

FROM java-base AS gateway
COPY --from=gateway-build /src/gateway/target/gateway-*.jar /app/app.jar
EXPOSE 8090

FROM python:3.12-slim-bookworm AS ai
WORKDIR /app
ENV PYTHONDONTWRITEBYTECODE=1 PYTHONUNBUFFERED=1
COPY ai/requirements.txt .
RUN pip install --no-cache-dir -r requirements.txt && python -c "import docx, fastapi, openai, pymongo, pypdf, uvicorn"
COPY ai/prepare_model.py ai/bge.py ai/model-notice.md ./
RUN python prepare_model.py
COPY ai/service.py ai/chat_tools.py ai/interview_graph.py ai/recommendations.py ai/skill-aliases.json ./
USER 10001:10001
EXPOSE 8091
CMD ["python", "-m", "uvicorn", "service:app", "--host", "0.0.0.0", "--port", "8091", "--no-access-log"]
