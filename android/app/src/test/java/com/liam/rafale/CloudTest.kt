package com.liam.rafale

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

class CloudTest {
    /** Vecteurs officiels de la doc AWS « Signature Calculations » (GET Object et URL pré-signée). */
    @Test fun sigV4OfficialVectors() {
        val d = 1_369_353_600_000L   // 2013-05-24T00:00:00Z
        val v = SigV4("AKIAIOSFODNN7EXAMPLE", "wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY", "us-east-1")
        val empty = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
        val auth = v.sign("GET", "https://examplebucket.s3.amazonaws.com/test.txt", mapOf("Range" to "bytes=0-9"), empty, d)["Authorization"]
        assertEquals("AWS4-HMAC-SHA256 Credential=AKIAIOSFODNN7EXAMPLE/20130524/us-east-1/s3/aws4_request, " +
            "SignedHeaders=host;range;x-amz-content-sha256;x-amz-date, " +
            "Signature=f0e8bdb87c964420e857bd35b5d6ed310bd44f0170aba48dd91039c6036bdb41", auth)
        val pre = v.presign("https://examplebucket.s3.amazonaws.com/test.txt", expires = 86_400, date = d)
        assertTrue(pre, pre.endsWith("X-Amz-Signature=aeeed9bbccd4d02ee5c0109b86d86835f995330da4c265957d157751f604d404"))
    }

    @Test fun folders() {
        assertEquals("a/b", cleanFolder(" /a//./../b/ ").removePrefix("/"))
        assertEquals("/srv/up", cleanFolder("/srv/..//up/"))
        assertEquals("x/y", cleanFolder("x\\..\\y"))
        assertEquals("", cleanFolder(" .. "))
        assertEquals("/", cleanFolder("/"))
        assertEquals("/srv/up/f.zip", Storage(kind = Kind.SFTP, folder = "/x").copy(folder = cleanFolder("/srv/up/")).key("f.zip"))
        assertEquals("/storage/emulated/0/Download/Films", treePath("com.android.externalstorage.documents", "primary:Download/Films"))
        assertEquals("/storage/emulated/0", treePath("com.android.externalstorage.documents", "primary:"))
        assertEquals("/storage/1A2B-3C4D/Vidéos", treePath("com.android.externalstorage.documents", "1A2B-3C4D:Vidéos"))
        assertEquals("/storage/emulated/0/Download/x", treePath("com.android.providers.downloads.documents", "raw:/storage/emulated/0/Download/x"))
        assertEquals(null, treePath("com.google.android.apps.docs.storage", "acc=1;doc=2"))
    }

    @Test fun keys() {
        assertEquals("a b/f.zip", Storage(folder = "/a b/").key("f.zip"))
        assertEquals("/srv/up/f.zip", Storage(kind = Kind.SFTP, folder = "/srv/up/").key("f.zip"))
        assertEquals("/f.zip", Storage(kind = Kind.FTP, folder = "/").key("f.zip"))
        assertEquals("a%20b/%C3%A9t%C3%A9%2B.zip", SigV4.encodePath("a b/été+.zip"))
    }

    // MARK: envois réels contre les serveurs locaux du Mac (RAFALE_IT=1, voir scratchpad/servers.sh)

    private fun env(k: String) = System.getenv(k) ?: ""
    private fun sha(f: File) = MessageDigest.getInstance("SHA-256").digest(f.readBytes()).joinToString("") { "%02x".format(it) }
    private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }
    private fun file(mb: Int) = File.createTempFile("rafale-it", ".bin").apply {
        deleteOnExit()
        val r = java.util.Random(42)
        outputStream().use { o -> val b = ByteArray(1 shl 20); repeat(mb) { r.nextBytes(b); o.write(b) } }
    }

    /** Envoie, vérifie le contenu via [fetch], supprime, vérifie la suppression via [exists]. */
    private fun roundTrip(b: Backend, key: String, f: File, fetch: (String) -> ByteArray, exists: (String) -> Boolean) {
        var last = 0L
        b.upload(f, key, Resume()) { last = it }
        assertEquals(f.length(), last)
        val got = fetch(key); if (sha(got) != sha(f)) println("DIFF size=${got.size} firstDiff=${got.indices.firstOrNull { got[it] != f.readBytes()[it] }}")
        assertEquals(sha(f), sha(got))
        println("${b.javaClass.simpleName} : ${f.length()} octets OK, lien ${b.link(key)}")
        b.delete(key)
        assertTrue(!exists(key))
    }

    private fun httpGet(url: String, headers: Map<String, String> = emptyMap()): Pair<Int, ByteArray> {
        val c = URL(url).openConnection() as HttpURLConnection
        headers.forEach { (k, v) -> c.setRequestProperty(k, v) }
        val code = c.responseCode
        return code to (if (code < 400) c.inputStream.readBytes() else ByteArray(0))
    }

    private val minio get() = Storage(kind = Kind.S3, endpoint = "http://127.0.0.1:${env("MINIO_PORT")}", region = "us-east-1",
        bucket = "rafale", accessKey = "rafaleadmin", folder = "tests/é t", pathStyle = true)

    @Test fun s3MinIO() {
        assumeTrue(env("RAFALE_IT") == "1")
        val b = S3Backend(minio, "rafalesecret")
        val f = file(3)
        // lecture via l'URL pré-signée : valide aussi presign()
        roundTrip(b, minio.key("simple fichier+.bin"), f, { httpGet(b.link(it)).second }, { httpGet(b.link(it)).first == 200 })
    }

    @Test fun s3MultipartWithResume() {
        assumeTrue(env("RAFALE_IT") == "1")
        val b = S3Backend(minio, "rafalesecret", threshold = 8L shl 20, partMin = 5L shl 20)
        val f = file(23)   // 5 parties de 5 Mio
        val key = minio.key("multipart.bin")
        val resume = Resume()
        // coupure simulée au milieu de la 3e partie
        val r = runCatching { b.upload(f, key, resume) { if (it > 12L shl 20) throw java.io.IOException("coupure") } }
        assertTrue(r.isFailure)
        assertEquals(2, resume.etags.size)
        assertTrue(resume.uploadId != null)
        var first = -1L
        b.upload(f, key, resume) { if (first < 0) first = it }
        assertEquals(10L shl 20, first)   // reprise après les 2 parties déjà envoyées
        assertEquals(sha(f), sha(httpGet(b.link(key)).second))
        println("S3 multipart repris : OK")
        b.delete(key)
        // abandon propre d'un multipart
        val r2 = Resume()
        runCatching { b.upload(f, key, r2) { if (it > 6L shl 20) throw java.io.IOException("stop") } }
        b.abort(key, r2)
        assertTrue(r2.uploadId == null)
    }

    @Test fun s3VirtualHostLinkShape() {
        val s = minio.copy(endpoint = "https://s3.eu-west-3.amazonaws.com", pathStyle = false, region = "eu-west-3")
        val u = S3Backend(s, "x").url("a b.txt")
        assertEquals("https://rafale.s3.eu-west-3.amazonaws.com/a%20b.txt", u)
    }

    @Test fun webdav() {
        assumeTrue(env("RAFALE_IT") == "1")
        val s = Storage(kind = Kind.WEBDAV, url = "http://127.0.0.1:${env("DAV_PORT")}/", user = "rafale", folder = "Rafale/sous dossier")
        val b = WebDavBackend(s, "davpass")
        val auth = mapOf("Authorization" to "Basic " + java.util.Base64.getEncoder().encodeToString("rafale:davpass".toByteArray()))
        roundTrip(b, s.key("vidéo test.bin"), file(2), { httpGet(b.link(it), auth).second }, { httpGet(b.link(it), auth).first == 200 })
        // mauvais mot de passe → AUTH
        val e = runCatching { WebDavBackend(s, "faux").upload(file(1), s.key("x.bin"), Resume()) {} }.exceptionOrNull()
        assertEquals(Reason.AUTH, (e as CloudException).reason)
    }

    private fun ftp(tls: Boolean) {
        assumeTrue(env("RAFALE_IT") == "1")
        val port = env(if (tls) "FTPS_PORT" else "FTP_PORT")
        val root = File(env("FTP_ROOT"))
        val s = Storage(kind = Kind.FTP, host = "127.0.0.1", port = port.toInt(), user = "rafale", tls = tls, folder = "/up/sous dossier")
        val b = FtpBackend(s, "ftppass")
        val f = file(2)
        val key = s.key("fichier ${if (tls) "tls" else "clair"}.bin")
        roundTrip(b, key, f, { File(root, it).readBytes() }, { File(root, it).exists() })
        // reprise : moitié du fichier déjà sur le serveur
        File(root, key).writeBytes(f.readBytes().copyOf(1 shl 20))
        var first = -1L
        b.upload(f, key, Resume(started = true)) { if (first < 0) first = it }
        assertTrue("reprise depuis $first", first > (1 shl 20))
        assertEquals(sha(f), sha(File(root, key)))
        println("FTP${if (tls) "S" else ""} reprise : OK")
        b.delete(key)
        val e = runCatching { FtpBackend(s, "faux").delete(key) }.exceptionOrNull()
        assertEquals(Reason.AUTH, (e as CloudException).reason)
    }

    @Test fun ftpPlain() = ftp(false)
    @Test fun ftpTls() { assumeTrue(env("FTPS_PORT").isNotEmpty()); ftp(true) }

    private fun ssh(kind: Kind) {
        assumeTrue(env("RAFALE_IT") == "1")
        val root = File(env("SSH_ROOT"))
        var hostKey: String? = null
        val s = Storage(kind = kind, host = "127.0.0.1", port = env("SSH_PORT").toInt(), user = env("USER"),
            folder = root.path + "/sous dossier")
        val pk = File(env("SSH_KEY")).readText()
        val b = SshBackend(s, pk) { hostKey = it }
        val key = s.key("fichier '${kind.name}'.bin")
        roundTrip(b, key, file(2), { File(it).readBytes() }, { File(it).exists() })
        assertTrue(hostKey != null)
        println("${kind.name} empreinte acceptée : ${SshBackend.fingerprint(hostKey!!)}")
        // empreinte mémorisée : passe ; empreinte différente : refusée
        SshBackend(s.copy(hostKey = hostKey), pk) { error("ne doit pas re-mémoriser") }.delete(key)
        val e = runCatching { SshBackend(s.copy(hostKey = "AAAA" + hostKey!!.drop(4).reversed()), pk) {}.delete(key) }.exceptionOrNull()
        assertEquals(Reason.HOST_KEY_CHANGED, (e as CloudException).reason)
        if (kind == Kind.SFTP) {
            // reprise SFTP
            val f = file(3)
            File(key).apply { parentFile.mkdirs() }.writeBytes(f.readBytes().copyOf(1 shl 20))
            var first = -1L
            b.upload(f, key, Resume(started = true)) { if (first < 0) first = it }
            assertTrue("reprise depuis $first", first >= (1 shl 20))
            assertEquals(sha(f), sha(File(key)))
            println("SFTP reprise : OK")
            b.delete(key)
        }
    }

    /** Mot de passe (keyboard-interactive / password) contre asyncssh, racine chrootée. */
    @Test fun sftpPassword() {
        assumeTrue(env("SSH_PW_PORT").isNotEmpty())
        val root = File(env("SSH_PW_ROOT"))
        val s = Storage(kind = Kind.SFTP, host = "127.0.0.1", port = env("SSH_PW_PORT").toInt(), user = "rafale", folder = "pw/sous dossier")
        roundTrip(SshBackend(s, "sshpass") {}, s.key("mot de passe.bin"), file(2), { File(root, it).readBytes() }, { File(root, it).exists() })
        val e = runCatching { SshBackend(s, "faux") {}.delete("x") }.exceptionOrNull()
        assertEquals(Reason.AUTH, (e as CloudException).reason)
    }

    @Test fun sftp() = ssh(Kind.SFTP)
    @Test fun scp() = ssh(Kind.SCP)
}
