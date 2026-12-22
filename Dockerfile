FROM postgres:16-bookworm AS postgres_tools
FROM python:3.12-slim
WORKDIR /app
RUN apt-get update && apt-get install -y --no-install-recommends libpq5 liblz4-1 libzstd1 && rm -rf /var/lib/apt/lists/*
COPY --from=postgres_tools /usr/lib/postgresql/16/bin/pg_dump /usr/lib/postgresql/16/bin/pg_restore /usr/local/bin/
COPY requirements-api.txt .
RUN pip install --no-cache-dir -r requirements-api.txt
COPY receipts ./receipts
USER 65534:65534
CMD ["uvicorn", "receipts.api:create_app", "--factory", "--host", "0.0.0.0", "--port", "8000"]
