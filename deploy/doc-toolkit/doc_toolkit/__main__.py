import argparse
import ipaddress
import logging
import os
from pathlib import Path

from waitress import serve

from .service import Config, create_application, load_limits


def main():
    parser = argparse.ArgumentParser(description="Private document toolkit service")
    parser.add_argument("--prune-expired-files", action="store_true")
    options = parser.parse_args()
    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(message)s")
    os.umask(0o077)
    contract = Path(__file__).resolve().parents[3] / "contracts" / "document-toolkit" / "limits.json"
    limits = load_limits(Path(os.environ.get("DOC_TOOLKIT_LIMITS_FILE", str(contract))))
    config = Config(
        issuer=os.environ["DOC_TOOLKIT_ISSUER"],
        caller=os.environ["DOC_TOOLKIT_ALLOWED_CALLER"],
        jwks_file=Path(os.environ["DOC_TOOLKIT_JWKS_FILE"]),
        state_dir=Path(os.environ["DOC_TOOLKIT_STATE_DIR"]),
        authority_mode=os.environ.get("DOC_TOOLKIT_AUTHORITY_MODE", "PORTAL"),
        offline_tenant=os.environ.get("DOC_TOOLKIT_OFFLINE_TENANT"),
        offline_app=os.environ.get("DOC_TOOLKIT_OFFLINE_APP"),
    )
    application = create_application(config, limits)
    if options.prune_expired_files:
        print(f"Expired files pruned: {application.spool.prune_expired_files()}")
        return
    host = str(ipaddress.ip_address(os.environ.get("DOC_TOOLKIT_BIND", "127.0.0.1")))
    port = int(os.environ.get("DOC_TOOLKIT_PORT", "18087"))
    serve(
        application, host=host, port=port, threads=8, connection_limit=16, inbuf_overflow=524288,
        max_request_header_size=32768, max_request_body_size=limits["multipart"]["maxRequestBytes"],
        cleanup_interval=5, channel_timeout=60, clear_untrusted_proxy_headers=True,
    )


if __name__ == "__main__":
    main()
