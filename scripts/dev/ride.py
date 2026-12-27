#!/usr/bin/env python3
"""One whole ride through the running stack, with two phones (make ride).

Signs up a rider and a driver through Envoy, approves the driver, and lets both open their
socket. Then: price, booking, the offer on the driver's phone, the car on the rider's phone,
PIN, end, payment, receipts, ratings. Every service, topic, login and certificate has a part
in it, so this is the shortest answer to "does it work?".

make check asks every service whether it is well. This asks whether they work together.
Needs what make audit needs: both services and the stand-ins. Deletes its accounts again.
"""
import pathlib
import random
import re
import sys
import threading
import time
import uuid

sys.dont_write_bytecode = True
sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[1] / "lib"))
from apps import STARTED, Person, Phone, both_services_run, check, edge, expect, failed, passed, redis  # noqa: E402


class Car:
    """Drives towards its goal and says every 2 s where it is, as the driver's app does."""

    def __init__(self, phone, lat, lng):
        self.phone, self.at, self.goal, self.on = phone, (lat, lng), (lat, lng), True
        self.trace = []   # every place it said it was at, with the time
        threading.Thread(target=self.drive, daemon=True).start()

    def drive(self):
        while self.on:
            step = [max(-0.00015, min(0.00015, goal - now)) for goal, now in zip(self.goal, self.at)]   # about 30 km/h
            self.at = tuple(round(now + s, 6) for now, s in zip(self.at, step))
            self.trace.append((time.time(), self.at))
            try:
                self.phone.position(*self.at)
            except OSError:
                return   # wait() then shows that the socket was closed
            time.sleep(2)


def approve(driver, admin):
    """The way of the back office: look, start the review, compare the licence, approve."""
    for decision in ({"action": "START_REVIEW"}, {"action": "APPROVE", "licenseNumber": driver.license}):
        version = edge("GET", f"/api/v1/admin/drivers/{driver.id}", admin.token).json.get("driver", {}).get("version")
        answer = edge("POST", f"/api/v1/admin/drivers/{driver.id}/decisions", admin.token, {**decision, "version": version})
        if answer.status != 200:
            return str(answer)
    return ""


def ride(rider, driver, admin):
    """Returns the places that were said, to look for them in the logs afterwards."""
    print("A whole ride with two phones")
    near = lambda value: round(value + random.uniform(-0.0004, 0.0004), 6)
    pickup, drop = (near(12.9716), near(77.5946)), (near(12.9352), near(77.6245))
    check("an admin approves the driver, with the number on the licence", approve(driver, admin))
    check("... who can now go online", expect(edge("PUT", "/api/v1/driver/availability", driver.token, {"online": True}), 200))
    phones = theirs, mine = Phone(rider), Phone(driver)
    car = Car(mine, near(12.9722), near(77.5946))
    try:
        steps(rider, driver, theirs, mine, car, pickup, drop)
    finally:
        car.on = False
        for phone in phones:
            phone.hang_up()
    log = redis("ACL", "LOG", "128").split("\nentry-id\n")   # one entry per login and command, not per try
    ours = [e for e in log if (m := re.search(r"\nusername\n(core|gateway)\n", e)) and int(re.search(r"timestamp-last-updated\n(\d+)|$", e)[1] or 0) >= STARTED * 1000]
    check("Redis has refused nothing to our services", [re.findall(r"\n(?:reason|object|username)\n(.*)", e) for e in ours])
    return {str(degrees) for place in (pickup, drop, *(at for _, at in car.trace)) for degrees in place}


def steps(rider, driver, theirs, mine, car, pickup, drop):
    def heard(phone, kind, seconds, what, fits=lambda m: True, since=0):
        at, message = phone.wait(kind, seconds, fits, since)
        check(what if at is None else f"{what} ({at - begun:.1f} s)", "" if at else message)
        return message if at else {}

    begun = time.time()
    if not heard(mine, "ack", 10, "the driver's phone says where the car is, and it is stored"):
        return
    quote = edge("POST", "/api/v1/quotes", rider.token, dict(zip(("pickupLat", "pickupLng", "dropLat", "dropLng"), pickup + drop)))
    price = next((o["amount"] for o in quote.json.get("options", []) if o["vehicleTier"] == "MINI"), None)
    begun = time.time()
    booked = edge("POST", "/api/v1/trips", rider.token, {"quoteToken": quote.json.get("quoteToken"), "vehicleTier": "MINI"}, {"Idempotency-Key": str(uuid.uuid4())})
    trip = booked.json.get("tripId")
    check("the rider sees a price and books", "" if price and booked.status == 201 else f"{quote}, {booked}")
    offer = heard(mine, "ride_offer", 15, "the driver's phone rings", lambda m: m["trip_id"] == trip)
    if not offer:
        return
    begun = accepted = time.time()
    answer = edge("POST", f"/api/v1/driver/offers/{offer['offer_id']}/accept", driver.token, {})
    check("... for the same price, and the driver accepts", expect(answer, 200) or ("" if offer["fare_minor_units"] == price else f"{price}, but the offer says {offer['fare_minor_units']}"))
    who = heard(theirs, "driver_assigned", 10, "the rider's phone shows who comes, with which car, and the PIN", lambda m: m["trip_id"] == trip)
    pin = who.get("ride_pin", "")
    car.goal = pickup
    heard(theirs, "driver_location", 15, "... and where the car is", lambda m: any((m["lat"], m["lng"]) == at for when, at in car.trace if when >= accepted), since=accepted)

    check("the driver arrives", expect(edge("POST", f"/api/v1/trips/{trip}/arrive", driver.token, {}), 200))
    wrong = edge("POST", f"/api/v1/trips/{trip}/start", driver.token, {"pin": f"{(int(pin or 0) + 1) % 10000:04}"})
    begun = time.time()
    right = edge("POST", f"/api/v1/trips/{trip}/start", driver.token, {"pin": pin})
    check("the ride starts with the rider's PIN and with no other", "" if wrong.status in (400, 403, 409, 422) and right.status == 200 else f"wrong PIN: {wrong}, right PIN: {right}")
    heard(theirs, "trip_started", 10, "... and the rider's phone knows")

    begun = ended = time.time()
    check("the driver ends the ride", expect(edge("POST", f"/api/v1/trips/{trip}/complete", driver.token, {}), 200))
    heard(theirs, "trip_completed", 10, "the rider's phone shows the price that was agreed", lambda m: m.get("fare_minor_units") == price)
    heard(theirs, "payment_updated", 20, "it is paid", lambda m: m.get("payment") == "PAID")
    slip = [edge("GET", f"/api/v1/trips/{trip}/receipt", person.token).json for person in (rider, driver)]
    check("both have a receipt: the rider's price is our fee and what the driver earned",
          "" if slip[0].get("amount") == price and slip[0].get("status") == "PAID" and slip[1].get("platformFee", 0) + slip[1].get("earned", 0) + slip[1].get("tax", 0) == price else slip)
    rated = [edge("POST", f"/api/v1/trips/{trip}/rating", person.token, {"stars": 5}) for person in (rider, driver)]
    check("both rate each other", "; ".join(filter(None, (expect(a, 200, 201, 204) for a in rated))))
    time.sleep(max(0, ended + 6 - time.time()))   # the car goes on and says so every 2 s
    late = [m for at, m in theirs.heard if m["type"] == "driver_location" and at > ended + 3]
    check("afterwards the rider does not see where the car goes", late)
    check("the driver goes home", expect(edge("PUT", "/api/v1/driver/availability", driver.token, {"online": False}), 200))


def main():
    both_services_run()
    try:
        rider, driver, admin = Person("Ride Asha"), Person("Ride Ravi", driver=True), Person("Ride Admin").made_admin()
        ride(rider, driver, admin)
    finally:
        left = [problem for person in Person.everybody if (problem := person.without_role().delete_account())]
    check("the accounts are deleted again", "; ".join(left))
    print()
    if failed:
        sys.exit(f"\033[31m{len(failed)} of {len(failed) + len(passed)} steps failed.\033[0m")
    print(f"\033[32mThe ride went well: all {len(passed)} steps.\033[0m")


if __name__ == "__main__":
    main()
