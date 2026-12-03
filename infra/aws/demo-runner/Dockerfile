# syntax=docker/dockerfile:1
# Build context: repository root.
# One-off VPC-internal ECS Fargate task image running tools/simulator (stdlib-only Python 3.12)
# for long-running Met Éireann weather imports (`import-weather`, bypassing ALB/nginx 60 s timeouts)
# and end-to-end demo scenario replays (`generate`, `replay`, `play-story`).
FROM python:3.12-alpine
RUN addgroup -S runner && adduser -S -G runner runner
WORKDIR /app
COPY --chown=runner:runner tools/simulator/src /app/src
COPY --chown=runner:runner tools/simulator/data /app/data
ENV PYTHONPATH=/app/src \
    PYTHONUNBUFFERED=1
USER runner
ENTRYPOINT ["python", "-m", "simulator"]
CMD ["--help"]
