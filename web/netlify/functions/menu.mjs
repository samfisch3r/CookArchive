const JSON_HEADERS = {
  'Content-Type': 'application/json; charset=utf-8',
  'Cache-Control': 'no-store'
};

function jsonResponse(body, status = 200) {
  return new Response(JSON.stringify(body), { status, headers: JSON_HEADERS });
}

export default async (req) => {
  const binId = process.env.JSONBIN_BIN_ID;
  const accessKey = process.env.JSONBIN_ACCESS_KEY;

  if (!binId || !accessKey) {
    return jsonResponse({ error: 'Server missing JSONBin configuration' }, 500);
  }

  const latestUrl = `https://api.jsonbin.io/v3/b/${binId}/latest`;
  const updateUrl = `https://api.jsonbin.io/v3/b/${binId}`;

  try {
    if (req.method === 'GET') {
      const res = await fetch(latestUrl, {
        method: 'GET',
        headers: { 'X-Access-Key': accessKey }
      });

      if (!res.ok) {
        return jsonResponse({ error: `Upstream GET failed (${res.status})` }, res.status);
      }

      const data = await res.json();
      return jsonResponse({ record: data.record ?? data }, 200);
    }

    if (req.method === 'POST') {
      const payload = await req.json();
      const action = payload?.action;

      if (action !== 'addWish' && action !== 'submitRating') {
        return jsonResponse({ error: 'Unsupported action' }, 400);
      }

      // Fetch current bin record first so we only mutate wishes or ratings
      const getRes = await fetch(latestUrl, {
        method: 'GET',
        headers: { 'X-Access-Key': accessKey }
      });

      if (!getRes.ok) {
        return jsonResponse({ error: `Upstream GET failed (${getRes.status})` }, getRes.status);
      }

      const getResult = await getRes.json();
      const record = (getResult && typeof getResult.record === 'object' && getResult.record !== null)
        ? getResult.record
        : {};

      if (action === 'addWish') {
        const title = typeof payload.title === 'string' ? payload.title.trim().slice(0, 120) : '';
        if (!title) {
          return jsonResponse({ error: 'Missing wish title' }, 400);
        }

        const recipeId = Number.isInteger(payload.recipeId) ? payload.recipeId : null;
        if (!Array.isArray(record.wishes)) record.wishes = [];

        record.wishes.push({
          id: 'wish_' + Date.now(),
          title,
          recipeId,
          requestedBy: 'Familie',
          timestamp: Date.now()
        });
      } else if (action === 'submitRating') {
        const title = typeof payload.title === 'string' ? payload.title.trim().slice(0, 120) : '';
        const date = typeof payload.date === 'string' ? payload.date.trim() : '';
        const rating = Number(payload.rating);

        if (!title || !/^\d{4}-\d{2}-\d{2}$/.test(date) || !Number.isInteger(rating) || rating < 1 || rating > 5) {
          return jsonResponse({ error: 'Invalid rating payload' }, 400);
        }

        if (!Array.isArray(record.ratings)) record.ratings = [];

        const existingIndex = record.ratings.findIndex(
          (r) => r.title === title && r.date === date
        );
        const ratingObj = {
          id: existingIndex >= 0 ? record.ratings[existingIndex].id : 'rating_' + Date.now(),
          title,
          rating,
          date,
          timestamp: Date.now()
        };

        if (existingIndex >= 0) {
          record.ratings[existingIndex] = ratingObj;
        } else {
          record.ratings.push(ratingObj);
        }
      }

      record.lastUpdated = Date.now();

      const putRes = await fetch(updateUrl, {
        method: 'PUT',
        headers: {
          'Content-Type': 'application/json',
          'X-Access-Key': accessKey
        },
        body: JSON.stringify(record)
      });

      if (!putRes.ok) {
        return jsonResponse({ error: `Upstream PUT failed (${putRes.status})` }, putRes.status);
      }

      return jsonResponse({ record }, 200);
    }

    return jsonResponse({ error: 'Method not allowed' }, 405);
  } catch (err) {
    console.error('Menu proxy error:', err);
    return jsonResponse({ error: 'Internal proxy error' }, 500);
  }
};
