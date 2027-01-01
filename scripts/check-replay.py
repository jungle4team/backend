"""Exercise a fresh local REPLAY session through Vite. Uses only virtual orders."""
import http.client
import json
import time
import uuid


def call(path, body=None, expected=200, header=True):
    connection = http.client.HTTPConnection("127.0.0.1", 15173, timeout=5)
    headers = {"Content-Type": "application/json"}
    if header:
        headers["X-Demo-Request"] = "1"
    try:
        connection.request("GET" if body is None else "POST", "/api/" + path,
                           None if body is None else json.dumps(body), headers)
        response = connection.getresponse()
        raw = response.read()
        if response.status != expected:
            raise RuntimeError((path, response.status, raw[:160]))
        return json.loads(raw)["data"] if expected == 200 else None
    finally:
        connection.close()


def until(check):
    for _ in range(60):
        result = check()
        if result:
            return result
        time.sleep(0.2)
    raise RuntimeError("No expected replay event within 12 seconds")


def state():
    s = call("demo/state")
    if (s["source"], s["venue"], s["symbol"]) != ("REPLAY", "KRX", "005930"):
        raise RuntimeError("Expected the local Samsung KRX simulation")
    return s


def order(side, price):
    terms = dict(clientOrderId=str(uuid.uuid4()), side=side, symbol="005930", limitPrice=price, quantity=1)
    draft = call("virtual-orders/drafts", terms)
    assert draft["expectedAmount"] == price and draft["projectedWeightPercent"] is not None
    path = "virtual-orders/" + draft["id"]
    approved = dict(terms=terms, confirmed=True)
    receipt = call(path + "/submit", approved)
    assert receipt["state"] in ("OPEN", "FILLED")
    assert call(path + "/submit", approved)["id"] == draft["id"]
    return path


def fill(path):
    def read():
        receipt = call(path)
        if receipt["state"] == "FILLED":
            assert receipt["filledQuantity"] == 1 and len(receipt["executions"]) == 1
            return receipt["executions"][0]["fill"]["price"]
    return until(read)


def run():
    if not __debug__:
        raise RuntimeError("Run without Python optimization so the checks execute")
    start = until(ready)
    existing = {n["id"] for n in call("notifications")}
    initial = start["balance"]["cash"]
    if start["orders"] or start["balance"]["quantity"] or initial != 10_000_000:
        raise RuntimeError("Restart with a fresh virtual account before testing")
    assert start["candles"] and start["tick"]["tradeStrengthPercent"] is not None
    rule = dict(symbol="005930", venue="KRX", condition="AT_OR_ABOVE", targetPrice=100000)
    call("price-alerts", rule, 403, header=False)
    call("price-alerts", dict(rule, reservation=dict(side="BUY", limitPrice=150000, quantity=1)), 400)
    alarm = call("price-alerts", rule)
    notice = until(lambda: next((n for n in call("notifications") if n["alertId"] == alarm["id"]), None))
    assert call("notifications/" + notice["id"] + "/read", {})["readAt"]
    buy = fill(order("BUY", start["book"]["asks"][4]["price"]))
    assert state()["balance"]["quantity"] == 1
    sell = fill(order("SELL", ready()["book"]["bids"][4]["price"]))
    cash = initial - buy + sell
    assert state()["balance"]["cash"] == cash and state()["balance"]["quantity"] == 0
    passive = order("BUY", 150000)
    assert state()["balance"]["availableCash"] == cash - 150000
    assert call(passive + "/cancel", {})["state"] == "CANCELED"
    end = state()
    assert end["balance"]["availableCash"] == cash and len(end["orders"]) == 3
    assert len([n for n in call("notifications") if n["id"] not in existing and n["kind"] == "EXECUTION"]) == 2
    print("PASS REPLAY / buy", buy, "/ sell", sell, "/ cash", cash, "/ cancel / dedup / alerts")


def ready():
    s = state()
    return s if s["ready"] else None


if __name__ == "__main__":
    run()
