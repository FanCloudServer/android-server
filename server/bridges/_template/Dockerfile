FROM python:3.12-slim

WORKDIR /app
RUN pip install --no-cache-dir "httpx>=0.27.0,<1.0.0"
COPY bridge.py .
CMD ["python", "-u", "bridge.py"]
