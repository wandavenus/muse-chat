#!/usr/bin/env python3
"""Deploy relay/worker.js to Cloudflare via the Muse cloudflare connector.

Uploads the Worker (Durable Object binding ROOMS -> ChatRoom, SQLite
storage) and enables its workers.dev subdomain. Idempotent: re-running
uploads a new version of the same script.
"""
import json
import os
import subprocess
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
SCRIPT_NAME = os.environ.get("WORKER_NAME", "muse-chat-relay")


def execute(code):
    args = json.dumps({"code": code})
    r = subprocess.run(
        ["/opt/hatch/bin/cloudflare", "execute", "--arguments-json", args],
        capture_output=True, text=True)
    print(r.stdout[-3000:])
    if r.returncode != 0:
        print(r.stderr[-3000:], file=sys.stderr)
        raise SystemExit(f"cloudflare execute failed ({r.returncode})")
    return r.stdout


def main():
    with open(os.path.join(HERE, "worker.js")) as f:
        worker_code = f.read()
    deploy_js = """
async () => {
  const code = %s;
  const metadata = {
    main_module: "worker.js",
    compatibility_date: "2026-12-01",
    bindings: [
      { type: "durable_object_namespace", name: "ROOMS", class_name: "ChatRoom" }
    ]
    // No migrations on redeploy: ChatRoom (SQLite, tag v1) already
    // exists; resending new_tag fails with error 10079.
  };
  const form = new FormData();
  form.append("metadata", new Blob([JSON.stringify(metadata)], { type: "application/json" }));
  form.append("worker.js", new Blob([code], { type: "application/javascript+module" }), "worker.js");
  const put = await cloudflare.request({
    method: "PUT",
    path: `/accounts/${accountId}/workers/scripts/%s`,
    body: form
  });
  const sub = await cloudflare.request({
    method: "POST",
    path: `/accounts/${accountId}/workers/scripts/%s/subdomain`,
    body: { enabled: true }
  });
  return { put_success: put.success, subdomain_success: sub.success };
}
""" % (json.dumps(worker_code), SCRIPT_NAME, SCRIPT_NAME)
    execute(deploy_js)
    print(f"deployed {SCRIPT_NAME}")


if __name__ == "__main__":
    main()
