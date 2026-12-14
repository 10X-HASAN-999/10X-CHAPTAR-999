package com.tenx.netlog

import android.app.Activity
import android.app.Service
import android.content.Intent
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Shader
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.net.VpnService
import android.os.*
import android.provider.Settings
import android.view.*
import android.widget.*
import java.io.*
import java.net.*
import java.text.SimpleDateFormat
import java.util.*
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.concurrent.thread

object NLog {
    val q = ConcurrentLinkedQueue<String>()
    @Volatile var on = false
    @Volatile var clears = 0
    private val f = SimpleDateFormat("HH:mm:ss", Locale.US)
    @Synchronized fun add(s: String) {
        q.add("${f.format(Date())} $s")
        while (q.size > 300) q.poll()
    }
}

class MainActivity : Activity() {
    private val h = Handler(Looper.getMainLooper())
    private lateinit var toggle: Button
    private val tick = object : Runnable {
        override fun run() {
            toggle.text = if (NLog.on) "VPN: ON (tap to stop)" else "VPN: OFF (tap to start)"
            h.postDelayed(this, 500)
        }
    }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        val l = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(40, 100, 40, 40) }
        val sz = (160 * resources.displayMetrics.density).toInt()
        l.addView(ImageView(this).apply { setImageResource(R.drawable.avatar); layoutParams = LinearLayout.LayoutParams(sz, sz) })
        fun btn(t: String, f: () -> Unit): Button {
            val x = Button(this).apply { text = t; setOnClickListener { f() } }
            l.addView(x); return x
        }
        fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
        btn("1. Overlay permission") {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
        }
        btn("2. Start floating bubble") {
            if (Settings.canDrawOverlays(this)) startService(Intent(this, OverlayService::class.java))
            else toast("Allow overlay first")
        }
        btn("Stop floating bubble") { stopService(Intent(this, OverlayService::class.java)) }
        toggle = btn("") { toggleVpn() }
        btn("Clear logs") { NLog.q.clear(); NLog.clears++ }
        setContentView(l)
    }

    private fun toggleVpn() {
        val svc = Intent(this, VpnLogService::class.java)
        if (NLog.on) { startService(svc.setAction("STOP")); return }
        val i = VpnService.prepare(this)
        if (i != null) startActivityForResult(i, 1) else startService(svc)
    }

    override fun onActivityResult(r: Int, res: Int, d: Intent?) {
        if (r == 1 && res == RESULT_OK) startService(Intent(this, VpnLogService::class.java))
    }

    override fun onResume() { super.onResume(); h.post(tick) }
    override fun onPause() { h.removeCallbacks(tick); super.onPause() }
}

class Conn(val src: ByteArray, val dst: ByteArray, val sport: Int, val dport: Int) {
    @Volatile var me = 0L
    @Volatile var peer = 0L
    @Volatile var sock: Socket? = null
}

class VpnLogService : VpnService() {
    private var tun: ParcelFileDescriptor? = null
    @Volatile private var run = false
    private val lock = Any()
    private var out: FileOutputStream? = null
    private val udp = ConcurrentHashMap<Int, DatagramSocket>()
    private val tcp = ConcurrentHashMap<String, Conn>()

    override fun onStartCommand(i: Intent?, f: Int, id: Int): Int {
        if (i?.action == "STOP") { stop(); return START_NOT_STICKY }
        if (!run) begin()
        return START_STICKY
    }

    override fun onRevoke() { stop() }
    override fun onDestroy() { if (run) stop(); super.onDestroy() }

    private fun begin() {
        val b = Builder().setSession("10X CHAPTAR").addAddress("10.8.0.2", 32)
            .addRoute("0.0.0.0", 0).addDnsServer("8.8.8.8").setMtu(1400)
        var n = 0
        for (p in listOf("com.dts.freefireth", "com.dts.freefiremax"))
            try { b.addAllowedApplication(p); n++ } catch (e: Exception) {}
        NLog.add(if (n > 0) "VPN ON (Free Fire only)" else "VPN ON (Free Fire not found, ALL apps)")
        tun = b.establish() ?: return
        run = true; NLog.on = true
        val fd = tun!!.fileDescriptor
        out = FileOutputStream(fd)
        thread {
            val inp = FileInputStream(fd); val buf = ByteArray(32768)
            try {
                while (run) {
                    val k = inp.read(buf)
                    if (k > 0) try { handle(buf.copyOf(k)) } catch (e: Exception) {}
                }
            } catch (e: Exception) {}
        }
    }

    private fun stop() {
        run = false; NLog.on = false
        try { tun?.close() } catch (e: Exception) {}
        udp.values.forEach { it.close() }; udp.clear()
        tcp.values.forEach { try { it.sock?.close() } catch (e: Exception) {} }; tcp.clear()
        NLog.add("VPN OFF")
        stopSelf()
    }

    private fun w(p: ByteArray) { synchronized(lock) { try { out?.write(p) } catch (e: Exception) {} } }
    private fun u16(b: ByteArray, o: Int) = ((b[o].toInt() and 255) shl 8) or (b[o + 1].toInt() and 255)
    private fun u32(b: ByteArray, o: Int) = (u16(b, o).toLong() shl 16) or u16(b, o + 2).toLong()
    private fun p16(b: ByteArray, o: Int, v: Int) { b[o] = (v shr 8).toByte(); b[o + 1] = v.toByte() }
    private fun p32(b: ByteArray, o: Int, v: Long) { p16(b, o, (v shr 16).toInt() and 0xffff); p16(b, o + 2, v.toInt() and 0xffff) }
    private fun sum(b: ByteArray, o: Int, n: Int, init: Long): Long {
        var s = init; var i = o
        while (i + 1 < o + n) { s += u16(b, i); i += 2 }
        if (n % 2 == 1) s += (b[o + n - 1].toInt() and 255) shl 8
        return s
    }
    private fun fold(s0: Long): Int { var s = s0; while ((s shr 16) > 0) s = (s and 0xffff) + (s shr 16); return (s.inv() and 0xffff).toInt() }
    private fun hex(b: ByteArray, n: Int = 10) = b.take(n).joinToString(" ") { "%02x".format(it) }

    private fun dns(d: ByteArray): String {
        val sb = StringBuilder(); var i = 12
        try { while (i < d.size && d[i].toInt() != 0) { val l = d[i].toInt(); sb.append(String(d, i + 1, l)).append('.'); i += l + 1 } } catch (e: Exception) {}
        return sb.toString()
    }

    private fun ipHead(p: ByteArray, proto: Int, s: ByteArray, d: ByteArray) {
        p[0] = 0x45; p16(p, 2, p.size); p[6] = 0x40; p[8] = 64; p[9] = proto.toByte()
        System.arraycopy(s, 0, p, 12, 4); System.arraycopy(d, 0, p, 16, 4)
        p16(p, 10, fold(sum(p, 0, 20, 0)))
    }

    private fun udpPkt(s: ByteArray, d: ByteArray, sp: Int, dp: Int, data: ByteArray, len: Int): ByteArray {
        val p = ByteArray(28 + len)
        ipHead(p, 17, s, d)
        p16(p, 20, sp); p16(p, 22, dp); p16(p, 24, 8 + len)
        System.arraycopy(data, 0, p, 28, len)
        return p
    }

    private fun tcpPkt(c: Conn, seq: Long, ack: Long, fl: Int, d: ByteArray = ByteArray(0)): ByteArray {
        val n = 40 + d.size; val p = ByteArray(n)
        ipHead(p, 6, c.dst, c.src)
        p16(p, 20, c.dport); p16(p, 22, c.sport); p32(p, 24, seq); p32(p, 28, ack)
        p[32] = 0x50; p[33] = fl.toByte(); p16(p, 34, 65535)
        System.arraycopy(d, 0, p, 40, d.size)
        val s = sum(p, 12, 8, 0) + 6 + (n - 20)
        p16(p, 36, fold(sum(p, 20, n - 20, s)))
        return p
    }

    private fun handle(p: ByteArray) {
        if ((p[0].toInt() shr 4) != 4) return
        val ihl = (p[0].toInt() and 15) * 4
        val proto = p[9].toInt()
        val src = p.copyOfRange(12, 16); val dst = p.copyOfRange(16, 20)
        val dip = InetAddress.getByAddress(dst).hostAddress
        val sp = u16(p, ihl); val dp = u16(p, ihl + 2)
        if (proto == 17) {
            val data = p.copyOfRange(ihl + 8, p.size)
            NLog.add("UDP $dip:$dp ${data.size}B ${hex(data)}" + if (dp == 53) " DNS ${dns(data)}" else "")
            val s = udp.getOrPut(sp) {
                DatagramSocket().also { ds ->
                    protect(ds)
                    thread {
                        val b = ByteArray(4096)
                        try {
                            while (run) {
                                val r = DatagramPacket(b, b.size)
                                ds.receive(r)
                                if (r.address.address.size == 4)
                                    w(udpPkt(r.address.address, src, r.port, sp, b, r.length))
                                NLog.add("UDP <- ${r.address.hostAddress}:${r.port} ${r.length}B")
                            }
                        } catch (e: Exception) {}
                    }
                }
            }
            s.send(DatagramPacket(data, data.size, InetAddress.getByAddress(dst), dp))
        } else if (proto == 6) {
            val seq = u32(p, ihl + 4); val fl = p[ihl + 13].toInt() and 63
            val off = ((p[ihl + 12].toInt() shr 4) and 15) * 4
            val len = (p.size - ihl - off).coerceAtLeast(0)
            val key = "$sp>$dip:$dp"
            val c = tcp[key]
            if ((fl and 2) != 0 && c == null) {
                val cn = Conn(src, dst, sp, dp)
                cn.peer = seq + 1; cn.me = System.nanoTime() and 0xfffffff
                tcp[key] = cn
                NLog.add("TCP connect $dip:$dp")
                thread {
                    try {
                        val s = Socket(); protect(s)
                        s.connect(InetSocketAddress(InetAddress.getByAddress(dst), dp), 6000)
                        cn.sock = s
                        w(tcpPkt(cn, cn.me, cn.peer, 0x12)); cn.me += 1
                        val ins = s.getInputStream(); val b = ByteArray(1300)
                        while (run) {
                            val k = ins.read(b)
                            if (k < 0) break
                            w(tcpPkt(cn, cn.me, cn.peer, 0x18, b.copyOf(k))); cn.me += k
                            NLog.add("TCP <- $dip:$dp ${k}B ${hex(b, 8)}")
                        }
                        w(tcpPkt(cn, cn.me, cn.peer, 0x11)); cn.me += 1
                    } catch (e: Exception) {
                        w(tcpPkt(cn, 0, cn.peer, 0x14))
                    }
                    tcp.remove(key)
                }
            } else if (c != null) {
                if ((fl and 4) != 0) { try { c.sock?.close() } catch (e: Exception) {}; tcp.remove(key); return }
                val s = c.sock ?: return
                if (len > 0) {
                    if (seq == c.peer) {
                        try { s.getOutputStream().write(p, ihl + off, len) } catch (e: Exception) {}
                        c.peer += len
                        NLog.add("TCP -> $dip:$dp ${len}B ${hex(p.copyOfRange(ihl + off, p.size), 8)}")
                    }
                    w(tcpPkt(c, c.me, c.peer, 0x10))
                }
                if ((fl and 1) != 0) {
                    c.peer = seq + len + 1
                    w(tcpPkt(c, c.me, c.peer, 0x10))
                    try { s.shutdownOutput() } catch (e: Exception) {}
                }
            }
        }
    }
}

class OverlayService : Service() {
    private lateinit var wm: WindowManager
    private lateinit var root: LinearLayout
    private val h = Handler(Looper.getMainLooper())
    private var tick: Runnable? = null
    override fun onBind(i: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        val d = resources.displayMetrics.density
        fun dp(v: Int) = (v * d).toInt()
        val bubble = OrbitView(this).apply { layoutParams = LinearLayout.LayoutParams(dp(80), dp(80)) }
        val txt = TextView(this).apply {
            setTextColor(Color.GREEN); textSize = 10f; typeface = Typeface.MONOSPACE
            setPadding(dp(6), dp(4), dp(6), dp(4))
        }
        val scroll = ScrollView(this).apply { addView(txt) }
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; visibility = View.GONE
            setBackgroundColor(Color.argb(220, 0, 0, 0))
            addView(scroll, LinearLayout.LayoutParams(dp(280), dp(220)))
        }
        root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; addView(bubble); addView(panel) }
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.START; x = 20; y = 250 }
        bubble.setOnTouchListener(object : View.OnTouchListener {
            var x0 = 0; var y0 = 0; var tx = 0f; var ty = 0f; var moved = false
            override fun onTouch(v: View, e: MotionEvent): Boolean {
                when (e.action) {
                    MotionEvent.ACTION_DOWN -> { x0 = lp.x; y0 = lp.y; tx = e.rawX; ty = e.rawY; moved = false }
                    MotionEvent.ACTION_MOVE -> {
                        if (Math.abs(e.rawX - tx) > 10 || Math.abs(e.rawY - ty) > 10) moved = true
                        lp.x = x0 + (e.rawX - tx).toInt(); lp.y = y0 + (e.rawY - ty).toInt()
                        wm.updateViewLayout(root, lp)
                    }
                    MotionEvent.ACTION_UP -> if (!moved) {
                        val open = panel.visibility == View.GONE
                        panel.visibility = if (open) View.VISIBLE else View.GONE
                        lp.width = if (open) dp(280) else WindowManager.LayoutParams.WRAP_CONTENT
                        wm.updateViewLayout(root, lp)
                    }
                }
                return true
            }
        })
        val lines = ArrayDeque<String>()
        var seen = NLog.clears
        wm.addView(root, lp)
        tick = object : Runnable {
            override fun run() {
                var changed = false
                if (seen != NLog.clears) { seen = NLog.clears; lines.clear(); changed = true }
                while (true) { val l = NLog.q.poll() ?: break; lines.addLast(l); if (lines.size > 80) lines.removeFirst(); changed = true }
                if (changed) { txt.text = lines.joinToString("\n"); scroll.post { scroll.fullScroll(View.FOCUS_DOWN) } }
                h.postDelayed(this, 500)
            }
        }
        h.post(tick!!)
    }

    override fun onDestroy() {
        tick?.let { h.removeCallbacks(it) }
        try { wm.removeView(root) } catch (e: Exception) {}
        super.onDestroy()
    }
}

class OrbitView(c: Context) : View(c) {
    private val bmp: Bitmap = BitmapFactory.decodeResource(resources, R.drawable.avatar)
    private val shader = BitmapShader(bmp, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val colors = intArrayOf(Color.RED, Color.YELLOW, Color.GREEN, Color.CYAN, Color.MAGENTA, Color.rgb(255, 140, 0))
    private var angle = 0f
    private val anim = ValueAnimator.ofFloat(0f, 360f).apply {
        duration = 3000; repeatCount = ValueAnimator.INFINITE
        interpolator = android.view.animation.LinearInterpolator()
        addUpdateListener { angle = it.animatedValue as Float; invalidate() }
    }

    override fun onAttachedToWindow() { super.onAttachedToWindow(); anim.start() }
    override fun onDetachedFromWindow() { anim.cancel(); super.onDetachedFromWindow() }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        val d = w * 0.6f
        val m = Matrix()
        m.setScale(d / bmp.width, d / bmp.height)
        m.postTranslate((w - d) / 2f, (h - d) / 2f)
        shader.setLocalMatrix(m)
    }

    override fun onDraw(cv: Canvas) {
        val cx = width / 2f; val cy = height / 2f
        paint.style = Paint.Style.FILL; paint.shader = shader
        cv.drawCircle(cx, cy, width * 0.3f, paint)
        paint.shader = null
        paint.style = Paint.Style.STROKE; paint.strokeWidth = width * 0.03f; paint.color = Color.RED
        cv.drawCircle(cx, cy, width * 0.3f, paint)
        paint.style = Paint.Style.FILL
        for (i in colors.indices) {
            val a = Math.toRadians((angle + i * 60.0))
            paint.color = colors[i]
            cv.drawCircle(cx + (width * 0.42f * Math.cos(a)).toFloat(), cy + (width * 0.42f * Math.sin(a)).toFloat(), width * 0.055f, paint)
        }
    }
}
