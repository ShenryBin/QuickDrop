FROM python:3.12-slim

ENV PYTHONUNBUFFERED=1

WORKDIR /app
RUN pip install --no-cache-dir aiohttp==3.11.18

COPY app.py /app/app.py

EXPOSE 18420
HEALTHCHECK --interval=30s --timeout=5s --start-period=5s --retries=3 \
  CMD python -c "import urllib.request; urllib.request.urlopen('http://127.0.0.1:18420/health', timeout=3)" || exit 1

CMD ["python", "/app/app.py"]
