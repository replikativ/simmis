# Turns the speech of calls and files into text, see server.py
FROM python:3.12-slim
RUN pip install --no-cache-dir transcribe-cpp==0.6.0 websockets==15.0.1 numpy==2.3.5 av==16.0.1
COPY server.py /server.py
USER 65534
ENV MODELS=/models PYTHONUNBUFFERED=1
CMD ["python", "/server.py"]
