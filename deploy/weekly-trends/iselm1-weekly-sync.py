#!/usr/bin/env python3
r"""주간 보안 동향 동기화: 구글 드라이브 폴더의 마크다운을 학습 문서 폴더로 받아 온다.

드라이브 파일  YYYY-MM-DD-N-최신-보안기술-동향.md  →  {OUT_DIR}/YYYY-MM-DD-N.md
(문서 API 의 이름 규칙이 [a-z0-9-] 라서 한글 부분은 떼어 낸다. 제목은 문서의 첫 "# " 줄)

- 인증: 서비스 계정 JSON 키(JWT, drive.readonly). 폴더를 서비스 계정 이메일에 "뷰어"로 공유해야 한다.
- 표준 라이브러리 + openssl 명령만 쓴다(서명). 설치할 패키지 없음.
- 바뀐 파일만 받는다(md5 비교). 드라이브에서 지운 문서는 여기서도 지운다
  (단, 목록이 비어 있으면 설정 오류일 수 있어 아무것도 지우지 않는다).
- 구글 문서(Google Docs)로 만들어진 경우에도 마크다운으로 내보내 받는다.
- 마크다운 기호가 모두 이스케이프된 문서(\# 제목, \*\*굵게\*\*, \[링크\](...))는 기호를 되살려 저장한다.

설정(환경 변수, systemd EnvironmentFile=/etc/iselm1-weekly.env):
  GOOGLE_KEY_FILE   서비스 계정 키 파일 (권한 600, git 에 올리지 않음)
  DRIVE_FOLDER_ID   드라이브 폴더 ID (폴더 주소 .../folders/<ID>)
  OUT_DIR           저장 폴더 (기본 /opt/iselm1/backend/docs/weekly/security)
"""
import base64
import json
import os
import re
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.parse
import urllib.request

SCOPE = "https://www.googleapis.com/auth/drive.readonly"
API = "https://www.googleapis.com/drive/v3"
NAME = re.compile(r"^(\d{4}-\d{2}-\d{2}-\d{1,3})-.*\.md$")
GOOGLE_DOC = "application/vnd.google-apps.document"
MAX_BYTES = 2 * 1024 * 1024
STATE = ".drive-md5.json"  # 드라이브 원본 md5 (저장본은 고쳐 쓰므로 md5 가 다르다). .md 가 아니라 문서 API 에는 안 보인다

# 줄 맨 앞이 이스케이프된 제목·목록·구분선·인용이면 "기호가 전부 이스케이프된 문서" 로 본다
OVER_ESCAPED = re.compile(r"^\\(#|-|\*|>)", re.M)
# 되살릴 기호. ~ (취소선), $ (수식), | (표), < (HTML), \ 는 그대로 둔다
UNESCAPE = re.compile(r"\\([#*_\-+.!\[\](){}`>:=])")


def normalize(data):
    text = data.decode("utf-8")
    if text.startswith("\ufeff"):
        text = text[1:]
    if OVER_ESCAPED.search(text):
        text = UNESCAPE.sub(r"\1", text)
    return text.encode("utf-8")


def log(msg):
    print(msg, flush=True)


def b64url(data):
    return base64.urlsafe_b64encode(data).rstrip(b"=").decode()


def http(url, data=None, headers=None):
    req = urllib.request.Request(url, data=data, headers=headers or {})
    try:
        with urllib.request.urlopen(req, timeout=60) as res:
            return res.read(MAX_BYTES + 1)
    except urllib.error.HTTPError as e:
        body = e.read(2000).decode("utf-8", "replace")
        raise SystemExit(f"HTTP {e.code} {url.split('?')[0]}: {body}")


def access_token(key_file):
    with open(key_file, encoding="utf-8") as f:
        key = json.load(f)
    now = int(time.time())
    header = b64url(json.dumps({"alg": "RS256", "typ": "JWT"}).encode())
    claims = b64url(json.dumps({
        "iss": key["client_email"], "scope": SCOPE, "aud": key["token_uri"],
        "iat": now, "exp": now + 3600,
    }).encode())
    signing_input = f"{header}.{claims}".encode()
    # 개인 키는 잠깐 권한 600 임시 파일로만 둔다
    with tempfile.NamedTemporaryFile("w", delete=False, suffix=".pem") as pem:
        os.chmod(pem.name, 0o600)
        pem.write(key["private_key"])
    try:
        sig = subprocess.run(["openssl", "dgst", "-sha256", "-sign", pem.name],
                             input=signing_input, capture_output=True, check=True).stdout
    finally:
        os.unlink(pem.name)
    body = urllib.parse.urlencode({
        "grant_type": "urn:ietf:params:oauth:grant-type:jwt-bearer",
        "assertion": f"{header}.{claims}.{b64url(sig)}",
    }).encode()
    res = json.loads(http(key["token_uri"], body, {"Content-Type": "application/x-www-form-urlencoded"}))
    return res["access_token"]


def list_files(token, folder):
    files, page = [], None
    while True:
        params = {
            "q": f"'{folder}' in parents and trashed = false",
            "fields": "nextPageToken, files(id, name, mimeType, md5Checksum, size)",
            "pageSize": "1000",
            "supportsAllDrives": "true",
            "includeItemsFromAllDrives": "true",
        }
        if page:
            params["pageToken"] = page
        res = json.loads(http(f"{API}/files?{urllib.parse.urlencode(params)}",
                              headers={"Authorization": f"Bearer {token}"}))
        files += res.get("files", [])
        page = res.get("nextPageToken")
        if not page:
            return files


def download(token, f):
    if f["mimeType"] == GOOGLE_DOC:
        url = f"{API}/files/{f['id']}/export?mimeType=text%2Fmarkdown"
    else:
        url = f"{API}/files/{f['id']}?alt=media&supportsAllDrives=true"
    data = http(url, headers={"Authorization": f"Bearer {token}"})
    if len(data) > MAX_BYTES:
        raise ValueError("파일이 2MB 를 넘음")
    data.decode("utf-8")  # UTF-8 이 아니면 ValueError
    return data


def main():
    key_file = os.environ.get("GOOGLE_KEY_FILE")
    folder = os.environ.get("DRIVE_FOLDER_ID", "")
    out_dir = os.environ.get("OUT_DIR", "/opt/iselm1/backend/docs/weekly/security")
    if not key_file or not re.fullmatch(r"[A-Za-z0-9_-]{10,}", folder):
        raise SystemExit("GOOGLE_KEY_FILE, DRIVE_FOLDER_ID 를 설정하세요")
    os.makedirs(out_dir, mode=0o755, exist_ok=True)

    token = access_token(key_file)
    # 공유되지 않은 폴더는 목록이 오류 없이 비어 보이므로 먼저 폴더에 접근되는지 확인한다
    try:
        http(f"{API}/files/{folder}?supportsAllDrives=true&fields=id",
             headers={"Authorization": f"Bearer {token}"})
    except SystemExit as e:
        raise SystemExit(f"폴더에 접근할 수 없음(서비스 계정 이메일에 폴더를 공유했는지 확인): {e}")
    wanted = {}
    for f in list_files(token, folder):
        m = NAME.match(f["name"])
        if not m:
            continue
        slug = m.group(1)
        if slug in wanted:
            log(f"건너뜀(이름 중복): {f['name']}")
            continue
        wanted[slug] = f

    state_path = os.path.join(out_dir, STATE)
    try:
        with open(state_path, encoding="utf-8") as sf:
            state = json.load(sf)
    except (OSError, ValueError):
        state = {}

    changed = 0
    for slug, f in sorted(wanted.items()):
        path = os.path.join(out_dir, slug + ".md")
        if f.get("md5Checksum") and os.path.exists(path) and state.get(slug) == f["md5Checksum"]:
            continue
        try:
            data = normalize(download(token, f))
        except ValueError as e:
            log(f"건너뜀({e}): {f['name']}")
            continue
        state[slug] = f.get("md5Checksum")
        if os.path.exists(path):
            with open(path, "rb") as old:
                if old.read() == data:
                    continue
        tmp = path + ".tmp"
        with open(tmp, "wb") as out:
            out.write(data)
        os.chmod(tmp, 0o644)
        os.replace(tmp, path)
        changed += 1
        log(f"받음: {f['name']} → {slug}.md")

    state = {k: v for k, v in state.items() if k in wanted}
    with open(state_path + ".tmp", "w", encoding="utf-8") as sf:
        json.dump(state, sf)
    os.replace(state_path + ".tmp", state_path)

    removed = 0
    if wanted:
        for name in os.listdir(out_dir):
            slug = name[:-3] if name.endswith(".md") else None
            if slug and re.fullmatch(r"\d{4}-\d{2}-\d{2}-\d{1,3}", slug) and slug not in wanted:
                os.unlink(os.path.join(out_dir, name))
                removed += 1
                log(f"지움(드라이브에 없음): {name}")
    log(f"완료: 드라이브 {len(wanted)}개, 받음 {changed}, 지움 {removed}")


if __name__ == "__main__":
    try:
        main()
    except subprocess.CalledProcessError as e:
        sys.exit(f"서명 실패: {e.stderr.decode('utf-8', 'replace')}")
