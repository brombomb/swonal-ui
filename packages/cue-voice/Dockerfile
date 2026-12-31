FROM python:3.12-slim-bookworm AS model
ADD --checksum=sha256:60703707bc05ccd48d60e1eb723f38b07d6e474795a0b6a588d7220400e0f7a4 \
    https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/kokoro-multi-lang-v1_0.tar.bz2 /model.tar.bz2
RUN python -c "import tarfile; tarfile.open('/model.tar.bz2').extractall('/', filter='data')" \
    && mv /kokoro-multi-lang-v1_0 /model

FROM python:3.12-slim-bookworm
COPY --chmod=0644 requirements.txt /app/
RUN pip install --no-cache-dir --only-binary :all: -r /app/requirements.txt
COPY --from=model /model /model
COPY --chmod=0644 server.py /app/
RUN useradd --uid 10001 cue && mkdir /clips && chown cue /clips
USER cue
VOLUME /clips
EXPOSE 8880
CMD ["python", "/app/server.py"]
