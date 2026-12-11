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
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class VoidlyClient
{
	private static final String BASE = "https://api.voidly.ai";
	private static final int MAX_RESPONSE_BYTES = 131072;
	private static final Pattern SESSION_ID_PATTERN = Pattern.compile("^sess_[A-Za-z0-9-]{1,80}$");
	private static final Pattern REGION_ID_PATTERN = Pattern.compile("^[a-z0-9-]{1,80}$");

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
			if (health == null || !health.optBoolean("ok", false))
			{
				continue;
			}
			String id = o.optString("id", "");
			if (REGION_ID_PATTERN.matcher(id).matches())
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
		String id = res.optString("id", "");

		if (!SESSION_ID_PATTERN.matcher(id).matches())
		{
			throw new IOException("invalid session id");
		}

		try
		{
			if (res.has("clientPrivateKey"))
			{
				throw new IOException("server sent clientPrivateKey");
			}
			if (!"wireguard-udp".equals(res.optString("effective_transport")))
			{
				throw new IOException("unsupported transport");
			}
			if (!regionId.equals(res.optString("regionId")))
			{
				throw new IOException("wrong region");
			}

			long expires = parseTime(res.getString("expiresAt"));
			if (expires <= System.currentTimeMillis())
			{
				throw new IOException("session expired");
			}

			JSONObject wg = res.getJSONObject("wg");
			String config = wg.getString("config");

			if (countMatches(config, "(?im)^\\[Interface\\]") != 1)
			{
				throw new IOException("invalid interface section");
			}

			config = removePrivateKeyLines(config);
			config = injectPrivateKey(config, priv);

			if (countMatches(config, "(?im)^\\[Peer\\]") != 1)
			{
				throw new IOException("invalid peer");
			}
			if (countMatches(config, "(?im)^\\s*PrivateKey\\s*=") != 1)
			{
				throw new IOException("invalid private key section");
			}

			String serverPub = wg.optString("serverPublicKey", "");
			String serverEndpoint = wg.optString("endpoint", "");
			if (!serverPub.isEmpty())
			{
				String cfgPub = extractValue(config, "(?im)^\\s*PublicKey\\s*=\\s*(\\S+)");
				if (!serverPub.equals(cfgPub))
				{
					throw new IOException("server public key mismatch");
				}
			}
			if (!serverEndpoint.isEmpty())
			{
				String cfgEndpoint = extractValue(config, "(?im)^\\s*Endpoint\\s*=\\s*(\\S+)");
				if (!serverEndpoint.equals(cfgEndpoint))
				{
					throw new IOException("server endpoint mismatch");
				}
			}

			String allowedIps = extractValue(config, "(?im)^\\s*AllowedIPs\\s*=\\s*(.+)$");
			if (allowedIps == null || !allowedIps.contains("0.0.0.0/0") || !allowedIps.contains("::/0"))
			{
				throw new IOException("missing default route");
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
		if (id == null || !SESSION_ID_PATTERN.matcher(id).matches())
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
		try
		{
			return java.time.Instant.parse(value).toEpochMilli();
		}
		catch (NoClassDefFoundError | Exception ignored)
		{
		}
		String cleaned = value
			.replaceAll("\\.\\d+", "")
			.replaceAll("Z$", "");
		SimpleDateFormat format = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US);
		format.setTimeZone(TimeZone.getTimeZone("UTC"));
		return format.parse(cleaned).getTime();
	}

	private static String removePrivateKeyLines(String config)
	{
		StringBuilder sb = new StringBuilder(config.length());
		for (String line : config.split("\r?\n", -1))
		{
			String stripped = line;
			int hash = stripped.indexOf('#');
			if (hash >= 0)
			{
				stripped = stripped.substring(0, hash);
			}
			stripped = stripped.trim();
			if (stripped.matches("(?i)PrivateKey\\s*=.*"))
			{
				continue;
			}
			sb.append(line).append('\n');
		}
		return sb.toString();
	}

	private static String injectPrivateKey(String config, String priv)
	{
		Matcher m = Pattern.compile("(?im)^(\\[Interface\\][^\\n]*)$").matcher(config);
		if (!m.find())
		{
			return config;
		}
		int insertPos = m.end();
		String injection = "\nPrivateKey = " + priv;
		return config.substring(0, insertPos) + injection + config.substring(insertPos);
	}

	private static int countMatches(String text, String regex)
	{
		Matcher m = Pattern.compile(regex).matcher(text);
		int n = 0;
		while (m.find())
		{
			n++;
		}
		return n;
	}

	private static String extractValue(String text, String regex)
	{
		Matcher m = Pattern.compile(regex).matcher(text);
		return m.find() ? m.group(1).trim() : null;
	}

	private static String call(String method, String path, JSONObject body) throws Exception
	{
		HttpURLConnection c = (HttpURLConnection) new URL(BASE + path).openConnection();
		try
		{
			c.setInstanceFollowRedirects(false);
			c.setUseCaches(false);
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
				int total = 0;
				while ((n = in.read(buf)) > 0)
				{
					total += n;
					if (total > MAX_RESPONSE_BYTES)
					{
						throw new IOException("response too large");
					}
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
