from urllib.parse import parse_qs, urlparse

from switchboard_gateway import pairing


def test_app_link_keeps_the_token_and_secret_out_of_anything_a_server_receives():
    """A browser sends a URL's path and query to the server but never its fragment. If the HTTPS app link is not verified and opens in a
    browser, the server must not see the enrollment token or the pairing secret, or it could enroll its own key (P3, P7)."""
    p = pairing.build("https://sb.example.org", "sbe_TOKEN", "gw_1", "KEY", "SECRET", "gateway")
    u = urlparse(p["app_link"])
    assert u.path == "/pair" and u.query == ""
    sent_to_server = u.path + "?" + u.query
    assert "sbe_TOKEN" not in sent_to_server and "SECRET" not in sent_to_server
    q = parse_qs(u.fragment)
    assert q["token"] == ["sbe_TOKEN"] and q["s"] == ["SECRET"] and q["gateway"] == ["gw_1"]
    assert p["link"].startswith("switchboard://pair?") and "SECRET" in p["link"]     # the custom scheme never goes to a server
