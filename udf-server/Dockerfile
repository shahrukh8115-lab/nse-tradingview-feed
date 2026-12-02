FROM python:3.12-slim
WORKDIR /app
COPY server.py /app/server.py
ENV PORT=8080
ENV NSE_DATA_DIR=/app/data/history
EXPOSE 8080
CMD ["python", "/app/server.py"]
