package org.strongswan.android.awg;

import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;
import org.strongswan.android.R;
import org.strongswan.android.utils.Str;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.SecureRandom;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;
import java.util.UUID;

public final class VoidlyClient
{
	private static final String BASE = "https://api.voidly.ai";

	public static final class Region
	{
		public final String id, label;

		Region(String id, String label)
		{
			this.id = id;
			this.label = label;
		}
	}

	private VoidlyClient()
	{
	}

	public static List<Region> regions() throws Exception
	{
		String text = call("GET", "/vpn/regions", null).trim();
		JSONArray arr = text.startsWith("[") ? new JSONArray(text) : new JSONObject(text).getJSONArray("regions");
		ArrayList<Region> out = new ArrayList<Region>();
		for (int i = 0; i < arr.length(); i++)
		{
			JSONObject o = arr.getJSONObject(i);
			JSONObject health = o.optJSONObject("health");
			if (health != null && !health.optBoolean("ok", false))
			{
				continue;
			}
			String id = o.getString("id");
			if (id.matches("[a-z0-9-]{1,80}"))
			{
				out.add(new Region(id, o.optString("city", id) + ", " + o.optString("country", "")));
			}
		}
		return out;
	}

	public static JSONObject issue(String regionId) throws Exception
	{
		byte[] key = new byte[32];
		new SecureRandom().nextBytes(key);
		key[0] &= (byte) 248;
		key[31] &= (byte) 127;
		key[31] |= (byte) 64;
		String priv = Base64.encodeToString(key, Base64.NO_WRAP);

		JSONObject body = new JSONObject();
		body.put("regionId", regionId);
		body.put("clientPubKey", Base64.encodeToString(AmneziaGateway.x25519Base(key), Base64.NO_WRAP));
		body.put("obfuscation", "none");

		JSONObject res = new JSONObject(call("POST", "/session", body));
		String id = res.getString("id");
		try
		{
			if (!"wireguard-udp".equals(res.optString("effective_transport")))
			{
				throw new IOException("unsupported transport");
			}
			if (!regionId.equals(res.getString("regionId")))
			{
				throw new IOException("wrong region");
			}
			long expires = parseTime(res.getString("expiresAt"));
			if (expires <= System.currentTimeMillis())
			{
				throw new IOException("session expired");
			}
			String config = res.getJSONObject("wg").getString("config")
				.replaceAll("(?im)^[ \\t]*PrivateKey[ \\t]*=.*\\r?\\n?", "")
				.replaceFirst("(?i)\\[Interface\\]", "[Interface]\nPrivateKey = " + priv);
			if (config.split("(?i)\\[Peer\\]", -1).length != 2)
			{
				throw new IOException("invalid peer");
			}
			JSONObject p = AwgConfig.fromConf(config);
			p.put("id", UUID.randomUUID().toString());
			p.put("voidly_session", id);
			p.put("voidly_region", regionId);
			p.put("voidly_expires", expires);
			return p;
		}
		catch (Exception e)
		{
			revoke(id);
			throw e;
		}
	}

	public static void revoke(final String id)
	{
		if (id == null || !id.matches("[A-Za-z0-9_-]{1,128}"))
		{
			return;
		}
		new Thread(() -> {
			try
			{
				call("DELETE", "/session/" + id, null);
			}
			catch (Exception ignored)
			{
			}
		}).start();
	}

	private static long parseTime(String value) throws Exception
	{
		SimpleDateFormat format = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US);
		format.setTimeZone(TimeZone.getTimeZone("UTC"));
		return format.parse(value).getTime();
	}

	private static String call(String method, String path, JSONObject body) throws Exception
	{
		HttpURLConnection c = (HttpURLConnection) new URL(BASE + path).openConnection();
		try
		{
			c.setInstanceFollowRedirects(false);
			c.setConnectTimeout(6500);
			c.setReadTimeout(8500);
			c.setRequestMethod(method);
			c.setRequestProperty("Accept", "application/json");
			c.setRequestProperty("User-Agent", "BardiaVPN/1.0");
			if (body != null)
			{
				c.setDoOutput(true);
				c.setRequestProperty("Content-Type", "application/json");
				try (OutputStream os = c.getOutputStream())
				{
					os.write(body.toString().getBytes("UTF-8"));
				}
			}
			int status = c.getResponseCode();
			if (status == 429)
			{
				throw new IOException(Str.get(R.string.wg_rate_limit));
			}
			if (status == 503)
			{
				throw new IOException(Str.get(R.string.wg_unavailable));
			}
			if (status < 200 || status >= 300)
			{
				throw new IOException("HTTP " + status);
			}
			ByteArrayOutputStream out = new ByteArrayOutputStream();
			try (InputStream in = c.getInputStream())
			{
				byte[] buf = new byte[4096];
				int n;
				while ((n = in.read(buf)) > 0)
				{
					out.write(buf, 0, n);
				}
			}
			return out.toString("UTF-8");
		}
		finally
		{
			c.disconnect();
		}
	}
}
