FROM python:3.12-slim

WORKDIR /app
RUN pip install --no-cache-dir aiohttp==3.11.18

COPY app.py /app/app.py

EXPOSE 18420
CMD ["python", "/app/app.py"]
