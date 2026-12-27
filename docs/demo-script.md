# Concord demo video: shot list (2–3 minutes)

What the video must show, in one take if possible: a customer order confirmed in the browser; the Operations
dashboard; Payment killed while demo orders are placed, the orders stuck; Payment back, the orders recovering on
screen; one order's event trace; the consistency report. Commands marked **off-camera** are typed in a terminal that
is not recorded (or cut out).

## Before recording (off-camera)

1. **Use a fresh data volume.** The consistency verdict only says "Consistent" on data that has only ever been
   written by the current code. If your everyday stack has older data, record on a separate copy instead of wiping it:

   ```sh
   git clone https://github.com/krishna17081708/ecommerce-microservices.git concord-demo
   cd concord-demo
   cp .env.example .env
   # optional, if the default ports are in use by your everyday stack: in .env set e.g.
   #   MYSQL_PORT=3317  KAFKA_PORT=9095  KAFKA_UI_PORT=8091  GATEWAY_PORT=8088
   docker compose -p concord-demo up -d
   ./mvnw clean install -DskipTests
   ```

   (`-p concord-demo` gives the copy its own containers and volumes; your everyday `concord` project is untouched.
   Only one set of services can run at a time, because ports 8081–8086 are fixed: stop the other set first.)
2. Start everything and check it:

   ```sh
   bash scripts/concord.sh start      # waits until all seven are UP
   bash scripts/concord.sh status
   ```

3. If the gateway is not on 8080, create `frontend/.env.local` with `VITE_API_BASE_URL=http://localhost:<port>`.
   Then `cd frontend && npm install && npm run dev`.
4. Browser: two windows side by side if the screen allows, otherwise two tabs.
   - Window A: http://localhost:5173, logged in as `alice@concord.test` (password `concord-demo-123`).
   - Window B: a **private** window (session storage is per tab, but a private window avoids mix-ups), logged in as
     `admin@concord.test`, on **Operations** (`/admin`).
   - Browser zoom ~110 % so the text is readable in the video.
5. Terminal C (off-camera) open in the repo folder, ready for `bash scripts/concord.sh stop payment`.
6. Check that Operations shows all seven services up and the verdict **Consistent** before pressing record.

## Shot list

| # | Time | On screen | What to do | What to say (one line) |
|---|---|---|---|---|
| 1 | 0:00–0:15 | README architecture diagram | scroll slowly over the diagram | "Six Spring Boot services, Kafka between them, one database each. The question: what happens to an order when a service dies?" |
| 2 | 0:15–0:40 | Window A, catalogue | as alice, add 2 × Black Cap, **Place order**; the order page goes PENDING → CONFIRMED in about 2 s; open the wallet | "Order, Inventory, Payment and Notification each did their step through Kafka; the wallet is charged exactly once." |
| 3 | 0:40–1:00 | Window B, Operations | point at: services (7 up), orders by state, stock, dead letters (0), consistency verdict | "The admin service reads every topic with its own consumer group and asks each service only about its own data." |
| 4 | 1:00–1:10 | Window B | **off-camera:** `bash scripts/concord.sh stop payment`. Within ~2 s Payment is struck through and red | "I've just killed the Payment service." |
| 5 | 1:10–1:35 | Window B, Demo traffic | choose **10** and press **Place 10 orders**. Orders go PENDING; after 10 s they turn **stuck** in a red frame with their age; the consistency verdict becomes **Cannot tell** with the Payment rules UNKNOWN | "Orders are accepted and stock is reserved, but nobody can charge them. The report refuses to say 'consistent' while it can't see Payment." |
| 6 | 1:35–1:45 | Window B | click one stuck order: the trace shows OrderCreated and StockReserved, Payment "can't tell" | "Here is where this order is waiting." |
| 7 | 1:45–2:10 | Window B, back to Operations | **off-camera:** `bash scripts/concord.sh start payment` (the JVM needs several seconds). Watch the stuck orders settle: confirmed, or cancelled where a demo wallet ran out or stock was short | "Payment comes back, resumes from its last committed Kafka offset, and every stuck order settles. Nothing was lost while it was down." |
| 8 | 2:10–2:30 | Window B, the same order's trace | the gap while Payment was down, then Payment, Order, Inventory and Notification handling every event; a redelivered copy, if any, marked as skipped | "Every event, who handled it, and when." |
| 9 | 2:30–2:50 | Window B, Consistency | wait for the next report (every 10 s): verdict back to **Consistent**, all six rules OK | "Stock taken equals stock in confirmed orders, money charged equals confirmed totals, every event handled once." |
| 10 | 2:50–3:00 | README test results | | "The same crash runs as an automated test, with numbers from real runs in the README." |

Timing notes:

- **Recovery is not instant after the restart.** The stop is a hard kill, so Kafka keeps the dead Payment consumers
  in their group until their session times out (45 s by default) and only then hands the partitions to the restarted
  Payment. In the M10 check Payment got its partitions back ~15 s after it was healthy, and the orders settled within
  20 s of it being healthy. Simplest: wait
  about 45 s after the stop before you restart Payment, then recovery follows within seconds; or keep talking over
  shot 7. (The automated test sets a 6 s session timeout, which is why it recovers in ~1.2 s.)
- Restart Payment well within **2 minutes** of placing the demo orders: that is Order's pending timeout (D3). After it,
  the stuck orders are cancelled with reason TIMEOUT and refunded/released instead. That is also correct, but not the
  story of this video.
- The demo customers are alice, bob and broke (₹0), chosen at random, so some demo orders are *meant* to end
  cancelled (payment failed or out of stock). Say so if the viewer sees cancellations.
- "Stuck" means PENDING for more than 10 s (`stuck-after` in the admin service's `application.yml`).

## After recording (off-camera)

```sh
bash scripts/concord.sh stop
docker compose -p concord-demo down       # keeps the demo data; add -v to delete it
```

Keep the video at 2–3 minutes, 1080p, no music needed. Upload it (e.g. unlisted on YouTube) and put the link at the
top of the README.
