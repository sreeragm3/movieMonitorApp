import re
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
        "text/html,application/xhtml+xml,"
        "application/xml;q=0.9,image/avif,"
        "image/webp,*/*;q=0.8"
    ),
    "Accept-Language": "en-IN,en;q=0.9",
}


def build_movie_pattern(movie_name: str):
    cleaned = movie_name.strip()
    if not cleaned:
        raise ValueError("Movie name cannot be empty.")

    prefix = r"\b" if re.match(r"^\w", cleaned) else ""
    suffix = r"\b" if re.match(r"\w$", cleaned) else ""
    return re.compile(f"{prefix}{re.escape(cleaned)}{suffix}", re.IGNORECASE)


def check_movie_in_html(movie_name: str, html: str) -> dict:
    try:
        pattern = build_movie_pattern(movie_name)
        soup = BeautifulSoup(html, "html.parser")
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


def check_movie_on_url(movie_name: str, url: str) -> dict:
    target_url = url.strip()
    if not target_url.startswith(("http://", "https://")):
        return {
            "found": False,
            "matched_text": "",
            "error": "URL must start with http:// or https://",
        }

    build_movie_pattern(movie_name)
    session = requests.Session()

    try:
        response = session.get(target_url, headers=HEADERS, timeout=TIMEOUT)

        if response.status_code == 403:
            server = response.headers.get("Server", "")
            cf_ray = response.headers.get("CF-RAY", "")
            details = ", ".join(part for part in (server, f"cf-ray={cf_ray}" if cf_ray else "") if part)
            suffix = f" [{details}]" if details else ""
            return {
                "found": False,
                "matched_text": "",
                "error": f"Access denied (403) by BookMyShow{suffix}.",
            }

        response.raise_for_status()
        return check_movie_in_html(movie_name, response.text)

    except Exception as exc:
        return {
            "found": False,
            "matched_text": "",
            "error": str(exc),
        }
    finally:
        session.close()