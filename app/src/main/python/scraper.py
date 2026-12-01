import re
from urllib.parse import urlparse
from bs4 import BeautifulSoup
import requests

TIMEOUT = 20

HEADERS = {
    "User-Agent": (
        "Mozilla/5.0 (Linux; Android 16; Mobile) "
        "AppleWebKit/537.36 (KHTML, like Gecko) "
        "Chrome/131.0.0.0 Mobile Safari/537.36"
    ),
    "Accept": (
        "text/html,application/xhtml+xml,application/xml;q=0.9,"
        "image/avif,image/webp,image/apng,*/*;q=0.8"
    ),
    "Accept-Language": "en-IN,en-US;q=0.9,en;q=0.8",
    "Accept-Encoding": "gzip, deflate, br",
    "Upgrade-Insecure-Requests": "1",
    "Sec-Fetch-Dest": "document",
    "Sec-Fetch-Mode": "navigate",
    "Sec-Fetch-Site": "same-origin",
    "Sec-Fetch-User": "?1",
}


def build_movie_pattern(movie_name: str):
    cleaned = movie_name.strip()
    if not cleaned:
        raise ValueError("Movie name cannot be empty.")

    # Use word boundaries when starting/ending with alphanumeric characters;
    # fall back to plain escaped matching if punctuation/symbols are at edges.
    prefix = r"\b" if re.match(r"^\w", cleaned) else ""
    suffix = r"\b" if re.match(r"\w$", cleaned) else ""
    return re.compile(f"{prefix}{re.escape(cleaned)}{suffix}", re.IGNORECASE)


def check_movie_on_url(movie_name: str, url: str) -> dict:
    target_url = url.strip()
    if not target_url.startswith(("http://", "https://")):
        return {
            "found": False,
            "matched_text": "",
            "error": "URL must start with http:// or https://",
        }

    pattern = build_movie_pattern(movie_name)
    parsed = urlparse(target_url)
    origin = f"{parsed.scheme}://{parsed.netloc}"

    session = requests.Session()
    session.headers.update(HEADERS)

    try:
        # Warm up session cookies on the site origin before requesting the target URL.
        # Ignore warmup failures so direct target requests can still proceed if root is restricted.
        try:
            session.get(f"{origin}/", timeout=TIMEOUT)
        except requests.RequestException:
            pass

        response = session.get(
            target_url,
            headers={"Referer": f"{origin}/"},
            timeout=TIMEOUT,
        )

        if response.status_code == 403:
            return {
                "found": False,
                "matched_text": "",
                "error": "Access denied (403) by site or Cloudflare.",
            }

        response.raise_for_status()

        soup = BeautifulSoup(response.text, "html.parser")
        title = soup.title.get_text(strip=True) if soup.title else ""
        if "attention required" in title.lower() or "just a moment" in title.lower():
            return {
                "found": False,
                "matched_text": "",
                "error": f"Blocked by Cloudflare ({title}).",
            }

        for element in soup.select(
            "header, footer, nav, script, style, noscript, iframe"
        ):
            element.decompose()

        page_text = soup.get_text(" ", strip=True)
        if len(page_text) < 200:
            return {
                "found": False,
                "matched_text": "",
                "error": f"Page content too short ({len(page_text)} chars); may be blocked or JS-rendered.",
            }

        match = pattern.search(page_text)
        if match:
            return {
                "found": True,
                "matched_text": match.group(0),
                "error": "",
            }

        return {
            "found": False,
            "matched_text": "",
            "error": "",
        }

    except Exception as exc:
        return {
            "found": False,
            "matched_text": "",
            "error": str(exc),
        }
    finally:
        session.close()