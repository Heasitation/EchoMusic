#!/usr/bin/env bash
# Arguments are file names only. Run from a trusted machine with GitHub CLI.
set +x
set -euo pipefail
unset GH_DEBUG
export GH_HOST=github.com
repo=Heasitation/EchoMusic
env_name=android-signing
endpoint="repos/$repo/environments/$env_name"
fail() { echo "$1" >&2; exit 1; }
[[ $# == 2 ]] || fail '用法：scripts/setup-signing.sh 原密钥库路径 密码文件路径'
[[ -s $1 && -s $2 ]] || fail '需要本地原密钥库和密码文件'
[[ "$(gh api "repos/$repo" --jq '.permissions.admin')" == true ]] || fail '需要仓库管理权限'
names=$(gh api "repos/$repo/environments" --paginate --jq '.environments[].name')
if grep -qx "$env_name" <<< "$names"; then
  existing=$(gh api "$endpoint/secrets" --jq '.total_count')
  [[ $existing == 0 ]] || fail '签名环境已有机密，停止以免覆盖。请在 GitHub 检查环境。'
  mode=$(gh api "$endpoint" --jq 'if .deployment_branch_policy == null then "open" elif .deployment_branch_policy.custom_branch_policies then "custom" else "protected" end')
  if [[ $mode == open && $(gh api "$endpoint" --jq '.protection_rules | length') != 0 ]]; then
    fail '环境已有保护规则，请在 GitHub 保留原规则并添加仅允许 main 的分支限制'
  fi
  [[ $mode != protected ]] || fail '请仅允许 main 分支部署到签名环境'
else
  mode=open
fi
if [[ $mode == open ]]; then
  echo '{"deployment_branch_policy":{"protected_branches":false,"custom_branch_policies":true}}' |
    gh api -X PUT "$endpoint" --input - --silent
fi
policies="$endpoint/deployment-branch-policies"
if [[ $(gh api "$policies" --jq '.total_count') == 0 ]]; then
  gh api -X POST "$policies" -f name=main -f type=branch --silent
fi
[[ $(gh api "$policies" --jq '.total_count == 1 and .branch_policies[0].type == "branch" and .branch_policies[0].name == "main"') == true ]] ||
  fail '签名环境必须仅允许 main 分支，不能允许标签或通配符'
gh api "$endpoint/secrets/public-key" --silent
[[ $(gh api "$endpoint/secrets" --jq '.total_count') == 0 ]] || fail '环境中已有机密，已停止'
fingerprint=$(keytool -J-Duser.language=en -list -v -keystore "$1" -storepass:file "$2" |
  awk '/SHA256: / {print tolower($2)}' | tr -d ':')
[[ $fingerprint == 2fc3580fa0da119945ff15dbabec09ee5c2b3470055eb1df858a6e43d6bdb05a ]] ||
  fail '原签名证书不匹配，已停止'
[[ $(awk 'END {print NR}' "$2") == 1 ]] || fail '密码文件必须只有一行'
# GitHub CLI encrypts the values for the environment. Never pass values as arguments.
tr -d '\r\n' < "$2" | gh secret set ANDROID_STORE_PASSWORD -R "$repo" -e "$env_name"
base64 < "$1" | tr -d '\r\n' | gh secret set ANDROID_KEYSTORE_BASE64 -R "$repo" -e "$env_name"
gh api "$endpoint/secrets" --jq '.secrets[].name'
