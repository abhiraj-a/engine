FROM python:3.12-slim
WORKDIR /app
COPY requirements.txt .
RUN pip install --no-cache-dir -r requirements.txt
COPY traffic.py .
RUN useradd --system --uid 10001 traffic
USER traffic
EXPOSE 8095 9600
CMD ["python", "traffic.py"]
