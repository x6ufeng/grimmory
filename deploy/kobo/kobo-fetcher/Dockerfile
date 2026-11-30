FROM python:3.12-slim
RUN pip install --no-cache-dir "curl_cffi==0.17.0"
WORKDIR /app
COPY app.py /app/app.py
ENV PYTHONUNBUFFERED=1 KOBO_FETCHER_PORT=8191
EXPOSE 8191
USER nobody
HEALTHCHECK --interval=60s --timeout=5s CMD python -c "import urllib.request;urllib.request.urlopen('http://127.0.0.1:8191/health',timeout=4)"
CMD ["python", "/app/app.py"]
