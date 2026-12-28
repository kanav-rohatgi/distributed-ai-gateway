#!/usr/bin/env bash
set -e
BASE_URL="http://localhost"
COST_TRACKING_URL="http://localhost:8082"
# Client names are unique and the database survives restarts, so each run uses a new one
CLIENT_NAME="demo-client-$(date +%s)"

# Take ADMIN_SECRET from the environment, or else from .env next to this script
ENV_FILE="$(dirname "$0")/.env"
if [ -z "$ADMIN_SECRET" ] && [ -f "$ENV_FILE" ]; then
  ADMIN_SECRET=$(grep '^ADMIN_SECRET=' "$ENV_FILE" | cut -d= -f2- || true)
fi
[ -z "$ADMIN_SECRET" ] && echo "ADMIN_SECRET is not set (see .env.example)" && exit 1

echo "=== 1. Generating API key ==="
RESPONSE=$(curl -s -X POST "$BASE_URL/admin/keys" \
  -H "X-Admin-Secret: $ADMIN_SECRET" \
  -H "Content-Type: application/json" \
  -d "{\"clientName\": \"$CLIENT_NAME\", \"rateLimitCapacity\": 5}")
echo "$RESPONSE"
API_KEY=$(echo "$RESPONSE" | grep -o '"apiKey":"[^"]*"' | cut -d'"' -f4)
[ -z "$API_KEY" ] && echo "Failed to get API key" && exit 1
echo "Key: $API_KEY"

echo ""
echo "=== 2. Cost Tracking Service — direct health check ==="
curl -s -X POST "$COST_TRACKING_URL/internal/usage" \
  -H "Content-Type: application/json" \
  -d "{\"clientId\": \"$CLIENT_NAME\", \"provider\": \"test\", \"tokensEstimate\": 1, \"status\": \"success\"}"
echo " (expect empty 200 OK — if this errors, cost-tracking-service is down)"

echo ""
echo "=== 3. Normal chat request ==="
curl -s -X POST "$BASE_URL/v1/chat" -H "Content-Type: application/json" \
  -H "Authorization: Bearer $API_KEY" -d '{"prompt": "say hello in 5 words"}'
echo ""

echo ""
echo "=== 4. No API key (should 401) ==="
curl -s -X POST "$BASE_URL/v1/chat" -H "Content-Type: application/json" \
  -d '{"prompt": "hi"}'
echo ""

echo ""
echo "=== 5. Hammering past rate limit (capacity 5) ==="
for i in {1..7}; do
  echo "--- Request $i ---"
  curl -s -X POST "$BASE_URL/v1/chat" -H "Content-Type: application/json" \
    -H "Authorization: Bearer $API_KEY" -d '{"prompt": "hi"}'
  echo ""
done
echo "Expected: first ~5 succeed, rest return 429"

echo ""
echo "=== 6. Verify usage was actually logged ==="
sleep 2
curl -s "$COST_TRACKING_URL/usage/$CLIENT_NAME"
echo ""
echo "(expect totalRequests to roughly match successful chats above)"

echo ""
echo "=== 7. Provider fallback ==="
echo "Ollama can't be reliably killed on macOS (its menu bar app respawns the"
echo "process). Instead, simulate it being down:"
echo ""
echo "  1. In docker-compose.yml, find LLM_PROVIDER_OLLAMA_BASE_URL under gateway-1, 2 and 3"
echo "     (it overrides config-repo/gateway-service.yml)"
echo "  2. Change port 11434 to 19999 in all three"
echo "  3. docker compose up -d    (a plain restart does not apply the change)"
echo "  4. Re-run a chat request: the response should say providerUsed: groq"
echo "  5. Change the port back to 11434 and run docker compose up -d again"

echo ""
echo "=== 8. Circuit breaker ==="
echo "With Ollama still down, fire several more requests — logs shift from"
echo "real connection-refused errors to instant CallNotPermittedException"

echo ""
echo "=== 9. Inspect Postgres directly ==="
echo "  docker exec -it distributed-ai-gateway-postgres-1 psql -U postgres -d cost_tracking"
echo "  Inside psql:"
echo "    \\dt                       -- list tables"
echo "    SELECT * FROM usage_log;   -- see logged requests"
echo "    SELECT * FROM api_keys;    -- see generated keys (hashed)"
echo "    \\q                        -- exit"

echo ""
echo "Demo complete."
