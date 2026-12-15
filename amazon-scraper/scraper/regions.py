"""Amazon marketplaces: region code -> (domain, Accept-Language, currency)."""

REGIONS: dict[str, dict] = {
    "us": {"domain": "www.amazon.com", "lang": "en-US,en;q=0.9", "currency": "USD"},
    "uk": {"domain": "www.amazon.co.uk", "lang": "en-GB,en;q=0.9", "currency": "GBP"},
    "ca": {"domain": "www.amazon.ca", "lang": "en-CA,en;q=0.9", "currency": "CAD"},
    "in": {"domain": "www.amazon.in", "lang": "en-IN,en;q=0.9", "currency": "INR"},
    "de": {"domain": "www.amazon.de", "lang": "de-DE,de;q=0.9,en;q=0.8", "currency": "EUR"},
    "fr": {"domain": "www.amazon.fr", "lang": "fr-FR,fr;q=0.9,en;q=0.8", "currency": "EUR"},
    "it": {"domain": "www.amazon.it", "lang": "it-IT,it;q=0.9,en;q=0.8", "currency": "EUR"},
    "es": {"domain": "www.amazon.es", "lang": "es-ES,es;q=0.9,en;q=0.8", "currency": "EUR"},
    "nl": {"domain": "www.amazon.nl", "lang": "nl-NL,nl;q=0.9,en;q=0.8", "currency": "EUR"},
    "be": {"domain": "www.amazon.com.be", "lang": "fr-BE,fr;q=0.9,en;q=0.8", "currency": "EUR"},
    "se": {"domain": "www.amazon.se", "lang": "sv-SE,sv;q=0.9,en;q=0.8", "currency": "SEK"},
    "pl": {"domain": "www.amazon.pl", "lang": "pl-PL,pl;q=0.9,en;q=0.8", "currency": "PLN"},
    "tr": {"domain": "www.amazon.com.tr", "lang": "tr-TR,tr;q=0.9,en;q=0.8", "currency": "TRY"},
    "ie": {"domain": "www.amazon.ie", "lang": "en-IE,en;q=0.9", "currency": "EUR"},
    "jp": {"domain": "www.amazon.co.jp", "lang": "ja-JP,ja;q=0.9,en;q=0.8", "currency": "JPY"},
    "au": {"domain": "www.amazon.com.au", "lang": "en-AU,en;q=0.9", "currency": "AUD"},
    "sg": {"domain": "www.amazon.sg", "lang": "en-SG,en;q=0.9", "currency": "SGD"},
    "ae": {"domain": "www.amazon.ae", "lang": "en-AE,en;q=0.9,ar;q=0.8", "currency": "AED"},
    "sa": {"domain": "www.amazon.sa", "lang": "en-SA,en;q=0.9,ar;q=0.8", "currency": "SAR"},
    "eg": {"domain": "www.amazon.eg", "lang": "en-EG,en;q=0.9,ar;q=0.8", "currency": "EGP"},
    "mx": {"domain": "www.amazon.com.mx", "lang": "es-MX,es;q=0.9,en;q=0.8", "currency": "MXN"},
    "br": {"domain": "www.amazon.com.br", "lang": "pt-BR,pt;q=0.9,en;q=0.8", "currency": "BRL"},
}

ALIASES = {"gb": "uk", "usa": "us", "com": "us", "co.uk": "uk", "india": "in", "japan": "jp",
           "germany": "de", "france": "fr", "italy": "it", "spain": "es", "canada": "ca",
           "australia": "au", "mexico": "mx", "brazil": "br", "uae": "ae"}


def resolve_region(region: str | None) -> str:
    r = (region or "us").strip().lower()
    r = ALIASES.get(r, r)
    if r not in REGIONS:
        # allow passing a domain like "amazon.de" / "www.amazon.co.jp"
        for code, cfg in REGIONS.items():
            if r.endswith(cfg["domain"].replace("www.", "")):
                return code
        raise ValueError(f"Unknown region '{region}'. Supported: {', '.join(REGIONS)}")
    return r
