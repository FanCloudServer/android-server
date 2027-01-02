FROM python:3.12-slim

WORKDIR /app
COPY requirements.txt .
RUN pip install --no-cache-dir -r requirements.txt \
    && adduser --disabled-password --gecos "" --no-create-home bridge

COPY bridge.py .
USER bridge

HEALTHCHECK --interval=60s --timeout=5s --start-period=10s --retries=3 \
    CMD python -c "import pathlib, sys; sys.exit(0 if 'bridge.py' in pathlib.Path('/proc/1/cmdline').read_text(errors='ignore') else 1)"

CMD ["python", "-u", "bridge.py"]
