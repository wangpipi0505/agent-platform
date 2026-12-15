FROM python:3.12.16-slim-trixie@sha256:4a68d3169325c47e1bafbb86425220f03fbdff6f079a419e8d39407183288217 AS base

ENV PYTHONDONTWRITEBYTECODE=1 PYTHONUNBUFFERED=1 PIP_DISABLE_PIP_VERSION_CHECK=1 PYTHONPATH=/work/deploy/doc-toolkit
WORKDIR /work
COPY deploy/doc-toolkit/requirements.lock /work/deploy/doc-toolkit/requirements.lock
RUN python -m pip --isolated install --no-cache-dir --only-binary=:all: --require-hashes -r /work/deploy/doc-toolkit/requirements.lock \
    && python -m pip check \
    && mkdir -p /var/lib/doc-toolkit \
    && chown 65532:65532 /var/lib/doc-toolkit
COPY docs/licenses/doc-toolkit.md /usr/share/doc/doc-toolkit/third-party.md
COPY docs/licenses/doc-toolkit /usr/share/doc/doc-toolkit/licenses
COPY deploy/doc-toolkit/doc_toolkit /work/deploy/doc-toolkit/doc_toolkit
COPY contracts/document-toolkit/limits.json /work/contracts/document-toolkit/limits.json
USER 65532:65532

FROM base AS golden
COPY deploy/doc-toolkit/tests /work/deploy/doc-toolkit/tests
COPY contracts/document-toolkit /work/contracts/document-toolkit
CMD ["python", "-m", "unittest", "discover", "-s", "deploy/doc-toolkit/tests", "-v"]

FROM base AS service
ENV DOC_TOOLKIT_BIND=0.0.0.0 DOC_TOOLKIT_PORT=8080 DOC_TOOLKIT_STATE_DIR=/var/lib/doc-toolkit
EXPOSE 8080
CMD ["python", "-m", "doc_toolkit"]
