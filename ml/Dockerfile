FROM python:3.12-slim
WORKDIR /app
COPY requirements.txt .
RUN pip install --no-cache-dir -r requirements.txt
COPY engine_ml ./engine_ml
RUN useradd --system --uid 10001 ml
USER ml
EXPOSE 9500
CMD ["python", "-m", "engine_ml.service"]
