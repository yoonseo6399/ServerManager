#!/bin/bash
set -euo pipefail
package_home="$(cd "$(dirname "$0")" && pwd)"
case "$(uname -m)" in arm64) arch=aarch64;; x86_64) arch=x64;; *) exit 1;; esac
case "${1:-}" in
 allow)
   [[ $# -eq 2 ]] || { echo "usage: $0 allow public-key.pub"; exit 2; }
   exec "$package_home/runtimes/$arch/Contents/Home/bin/java" -jar "$package_home/server-manager.jar" --runner-standing-ssh-consent=allow "--public-key-file=$2";;
 revoke|status)
   [[ $# -eq 1 ]] || exit 2
   exec "$package_home/runtimes/$arch/Contents/Home/bin/java" -jar "$package_home/server-manager.jar" "--runner-standing-ssh-consent=$1";;
 *) echo "usage: $0 {allow public-key.pub|revoke|status}"; exit 2;;
esac
