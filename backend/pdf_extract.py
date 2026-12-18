"""Isolated PDFium worker. Bytes in, ordered UTF-8 JSON pages out, no URL access."""
import contextlib
import json
import re
import sys
import time

import pypdfium2 as pdf

MAX_PAGES = 650
MAX_TEXT = 2_000_000


def normalize(value):
    # Keep rows, units, signs, and significant whitespace as printed by the source.
    value = value.replace("\uf06c", "•").replace("\u200b", "")
    value = re.sub(r"[\x00-\x08\x0b\x0c\x0e-\x1f]", "", value)
    return "\n".join(line.rstrip() for line in value.splitlines()).strip()


def scan_page(page, engine):
    width, height = page.get_size()
    if min(width, height) <= 0 or max(width, height) / min(width, height) > 8:
        return ""
    with contextlib.closing(page.render(scale=1750 / max(width, height))) as bitmap:
        lines, _ = engine(bitmap.to_numpy())
    return normalize("\n".join(line[1] for line in lines or []))


def extract(raw):
    pages, scanned = [], []
    total = 0
    engine = None
    start = time.monotonic()
    with pdf.PdfDocument(raw) as doc:
        if not 1 <= len(doc) <= MAX_PAGES:
            raise ValueError("page limit")
        for index in range(len(doc)):
            value = ""
            try:
                with contextlib.closing(doc[index]) as page:
                    with contextlib.closing(page.get_textpage()) as layer:
                        value = normalize(layer.get_text_bounded())
                    # Scanned pages sometimes carry just a footer or a page number.
                    usable = re.findall(r"[a-zA-Z0-9\u3400-\u9fff]", value)
                    if len(usable) < 10 or value.count("\ufffd") > len(usable) // 5:
                        value = ""
                        if engine is not False and time.monotonic() - start < 85:
                            if engine is None:
                                try:
                                    from rapidocr_onnxruntime import RapidOCR
                                    engine = RapidOCR()
                                except (ImportError, OSError, RuntimeError):
                                    engine = False
                            if engine:
                                value = scan_page(page, engine)
                                if value:
                                    scanned.append(index + 1)
            except Exception as exc:
                # One broken page must not discard text recovered from other pages.
                print(f"Page {index + 1}: {type(exc).__name__}", file=sys.stderr)
                value = ""
            total += len(value)
            if total > MAX_TEXT:
                raise ValueError("text limit")
            pages.append(value)
    return {"pages": pages, "ocr_pages": scanned}


if __name__ == "__main__":
    with contextlib.redirect_stdout(sys.stderr):
        result = extract(sys.stdin.buffer.read())
    sys.stdout.buffer.write(json.dumps(result, ensure_ascii=False).encode("utf-8"))
