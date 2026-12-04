"""SSRF-safe Shopee product URL resolver with OpenGraph parsing and slug fallback."""

import logging
import re
from html.parser import HTMLParser
from typing import Any
from urllib.parse import unquote, urlsplit

import httpx

from app.errors import AppError
from app.models.schemas import ResolvedProduct
from app.services.url_validator import (
    DnsResolver,
    fetch_with_safe_redirects,
    validate_external_url,
)

logger = logging.getLogger(__name__)

MAX_HTML_BYTES = 262_144
MAX_PRODUCT_NAME_LEN = 250

_SLUG_PATTERN = re.compile(r"^(.+)-i\.(\d+)\.(\d+)$")
_PATH_ID_PATTERN = re.compile(
    r"^/(?:product|opaanlp|universal-link/product)/(\d+)/(\d+)(?:/.*)?$"
)
_TITLE_SUFFIX_PATTERN = re.compile(
    r"\s*(?:\||-)\s*Shopee(?:\s+Indonesia)?\s*$",
    re.IGNORECASE,
)
_GENERIC_WALL_TITLES = frozenset(
    {
        "shopee",
        "shopee indonesia",
        "login",
        "masuk",
        "captcha",
        "verify",
    }
)


def _clean_product_name(raw_name: str, fallback: str = "Produk Shopee") -> str:
    cleaned = _TITLE_SUFFIX_PATTERN.sub("", raw_name).strip()
    cleaned = re.sub(r"\s+", " ", cleaned)
    if not cleaned or cleaned.lower() in _GENERIC_WALL_TITLES:
        return fallback[:MAX_PRODUCT_NAME_LEN]
    return cleaned[:MAX_PRODUCT_NAME_LEN]


def extract_ids_and_slug_from_url(url: str) -> tuple[str, str, str]:
    """Extract (shop_id, item_id, product_name) from canonical or product-path Shopee URLs."""
    parsed = urlsplit(url.strip())
    path = unquote(parsed.path or "")
    stripped_path = path.rstrip("/")
    last_segment = stripped_path.rsplit("/", 1)[-1] if stripped_path else ""

    slug_match = _SLUG_PATTERN.match(last_segment)
    if slug_match:
        raw_slug, shop_id, item_id = slug_match.groups()
        human_slug = re.sub(r"[-_]+", " ", raw_slug).strip()
        fallback = f"Produk Shopee {item_id}"
        return shop_id, item_id, _clean_product_name(human_slug, fallback=fallback)

    path_match = _PATH_ID_PATTERN.match(stripped_path)
    if path_match:
        shop_id, item_id = path_match.groups()
        return shop_id, item_id, f"Produk Shopee {item_id}"

    return "", "", "Produk Shopee"


class _OpenGraphHTMLParser(HTMLParser):
    """Lightweight stdlib HTML parser collecting public OpenGraph meta and title tags."""

    def __init__(self) -> None:
        super().__init__(convert_charrefs=True)
        self.meta: dict[str, str] = {}
        self._in_title = False
        self._title_parts: list[str] = []

    def handle_starttag(self, tag: str, attrs: list[tuple[str, str | None]]) -> None:
        lower_tag = tag.lower()
        if lower_tag == "title":
            self._in_title = True
            return
        if lower_tag != "meta":
            return
        attr_map = {k.lower(): (v or "") for k, v in attrs}
        key = (attr_map.get("property") or attr_map.get("name") or "").strip().lower()
        content = attr_map.get("content", "").strip()
        if key in {"og:title", "og:image", "product:price:amount"} and content:
            self.meta.setdefault(key, content)

    def handle_endtag(self, tag: str) -> None:
        if tag.lower() == "title":
            self._in_title = False

    def handle_data(self, data: str) -> None:
        if self._in_title:
            self._title_parts.append(data)

    @property
    def page_title(self) -> str:
        return "".join(self._title_parts).strip()


def _parse_int_price(raw_price: str | None) -> int | None:
    if not raw_price:
        return None
    normalized = raw_price.strip().replace(",", "")
    try:
        parsed = int(float(normalized))
    except ValueError:
        return None
    return parsed if parsed >= 0 else None


def parse_public_opengraph(html_text: str) -> dict[str, Any]:
    """Parse bounded public HTML for og:title, og:image, price, and fallback title."""
    parser = _OpenGraphHTMLParser()
    parser.feed(html_text[:MAX_HTML_BYTES])
    parser.close()

    raw_title = parser.meta.get("og:title") or parser.page_title
    cleaned_title = _TITLE_SUFFIX_PATTERN.sub("", raw_title).strip()
    cleaned_title = re.sub(r"\s+", " ", cleaned_title)
    if cleaned_title.lower() in _GENERIC_WALL_TITLES:
        cleaned_title = ""

    raw_image = parser.meta.get("og:image", "").strip()
    thumbnail_url = raw_image if raw_image.lower().startswith("https://") else None

    return {
        "title": cleaned_title[:MAX_PRODUCT_NAME_LEN],
        "thumbnail_url": thumbnail_url,
        "price": _parse_int_price(parser.meta.get("product:price:amount")),
    }


async def resolve_shopee_product(
    raw_url: str,
    *,
    client: httpx.AsyncClient | None = None,
    resolver: DnsResolver | None = None,
) -> ResolvedProduct:
    """Resolve Shopee shortlink/canonical URL via SSRF-safe redirects or clean slug fallback."""
    validated_initial = await validate_external_url(
        raw_url,
        platform="shopee",
        resolver=resolver,
    )

    headers = {
        "Accept": "text/html,application/xhtml+xml;q=0.9,*/*;q=0.8",
        "Accept-Language": "id-ID,id;q=0.9",
    }

    final_url = validated_initial
    response: httpx.Response | None = None
    try:
        final_url, response = await fetch_with_safe_redirects(
            validated_initial,
            platform="shopee",
            method="GET",
            headers=headers,
            timeout_seconds=10.0,
            client=client,
            resolver=resolver,
        )
    except AppError:
        raise
    except httpx.HTTPError as exc:
        logger.warning(
            "Shopee public fetch failed (%s); falling back to URL slug",
            type(exc).__name__,
        )

    shop_id, item_id, slug_name = extract_ids_and_slug_from_url(final_url)
    if not shop_id or not item_id:
        orig_shop, orig_item, orig_slug = extract_ids_and_slug_from_url(validated_initial)
        shop_id = shop_id or orig_shop
        item_id = item_id or orig_item
        if slug_name == "Produk Shopee" and orig_slug != "Produk Shopee":
            slug_name = orig_slug

    if response is not None and response.status_code == 200:
        og = parse_public_opengraph(response.text)
        if og["title"]:
            return ResolvedProduct(
                shopee_url=validated_initial,
                resolved_url=final_url,
                shop_id=shop_id,
                item_id=item_id,
                product_name=og["title"],
                price=og["price"],
                original_price=None,
                commission_rate=None,
                thumbnail_url=og["thumbnail_url"],
                resolution_source="opengraph",
            )

    if response is not None and response.status_code != 200:
        logger.info(
            "Shopee public GET returned HTTP %d; using slug fallback for resolved_url=%s",
            response.status_code,
            final_url,
        )

    return ResolvedProduct(
        shopee_url=validated_initial,
        resolved_url=final_url,
        shop_id=shop_id,
        item_id=item_id,
        product_name=slug_name,
        price=None,
        original_price=None,
        commission_rate=None,
        thumbnail_url=None,
        resolution_source="slug_fallback",
    )
