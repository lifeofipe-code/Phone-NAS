package app.phonenas.server

import app.phonenas.storage.Entry
import app.phonenas.storage.NasStorage
import app.phonenas.storage.SafStorage
import app.phonenas.storage.StorageException
import java.net.URI
import java.net.URLEncoder
import java.util.UUID

/** Minimal WebDAV (class 1 + fake locks) so Windows, macOS Finder and Linux can mount the NAS. */
class WebDav(private val storage: NasStorage, private val nas: NasHandler) {

    fun handle(req: HttpRequest, rawPath: String): HttpResponse {
        val path = SafStorage.normalize(rawPath)
        return try {
            when (req.method) {
                "OPTIONS" -> HttpResponse(200)
                    .header("DAV", "1, 2")
                    .header("MS-Author-Via", "DAV")
                    .header("Allow", "OPTIONS, GET, HEAD, PUT, DELETE, MKCOL, MOVE, COPY, PROPFIND, PROPPATCH, LOCK, UNLOCK")
                "PROPFIND" -> propfind(req, path)
                "PROPPATCH" -> proppatch(req, path)
                "GET", "HEAD" -> {
                    val e = storage.stat(path) ?: return HttpResponse(404)
                    if (e.isDir) HttpResponse.text(200, "PhoneNAS folder. Mount this address as a WebDAV drive.")
                    else nas.serveFile(req, path, false)
                }
                "PUT" -> {
                    val r = nas.upload(req, path, true)
                    HttpResponse(r.status)
                }
                "DELETE" -> { storage.delete(path); nas.log(req, "Deleted $path"); HttpResponse(204) }
                "MKCOL" -> {
                    if (req.contentLength > 0) return HttpResponse(415)
                    storage.mkdir(path); HttpResponse(201)
                }
                "MOVE", "COPY" -> moveCopy(req, path)
                "LOCK" -> lock(req, path)
                "UNLOCK" -> HttpResponse(204)
                else -> HttpResponse(405)
            }
        } catch (e: StorageException) {
            HttpResponse.text(e.status, e.message ?: "")
        }
    }

    private fun href(req: HttpRequest, path: String, dir: Boolean): String {
        val enc = SafStorage.split(path).joinToString("/") { URLEncoder.encode(it, "UTF-8").replace("+", "%20") }
        val base = "${req.prefix}/dav/" + enc
        return if (dir && !base.endsWith("/")) "$base/" else base
    }

    private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

    private fun propXml(req: HttpRequest, path: String, e: Entry, root: Boolean): String {
        val sb = StringBuilder()
        sb.append("<D:response><D:href>").append(esc(href(req, path, e.isDir))).append("</D:href><D:propstat><D:prop>")
        val name = if (root) storage.label.substringAfterLast('/') else e.name
        sb.append("<D:displayname>").append(esc(name)).append("</D:displayname>")
        sb.append("<D:getlastmodified>").append(httpDate(e.mtime)).append("</D:getlastmodified>")
        sb.append("<D:creationdate>").append(iso(e.mtime)).append("</D:creationdate>")
        if (e.isDir) {
            sb.append("<D:resourcetype><D:collection/></D:resourcetype>")
            if (root) {
                val (free, total) = storage.space()
                sb.append("<D:quota-available-bytes>").append(free).append("</D:quota-available-bytes>")
                if (total > 0) sb.append("<D:quota-used-bytes>").append(total - free).append("</D:quota-used-bytes>")
            }
        } else {
            sb.append("<D:resourcetype/>")
            sb.append("<D:getcontentlength>").append(e.size).append("</D:getcontentlength>")
            sb.append("<D:getcontenttype>").append(esc(e.mime)).append("</D:getcontenttype>")
            sb.append("<D:getetag>\"").append(e.mtime.toString(16)).append('-').append(e.size.toString(16)).append("\"</D:getetag>")
        }
        sb.append("<D:supportedlock><D:lockentry><D:lockscope><D:exclusive/></D:lockscope><D:locktype><D:write/></D:locktype></D:lockentry></D:supportedlock>")
        sb.append("</D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response>")
        return sb.toString()
    }

    private fun iso(ms: Long): String = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", java.util.Locale.US)
        .apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }.format(ms)

    private fun propfind(req: HttpRequest, path: String): HttpResponse {
        val e = storage.stat(path) ?: return HttpResponse(404)
        val depth = req.header("depth") ?: "1"
        val sb = StringBuilder("<?xml version=\"1.0\" encoding=\"utf-8\"?><D:multistatus xmlns:D=\"DAV:\">")
        val isRoot = path == "/"
        sb.append(propXml(req, path, e, isRoot))
        if (e.isDir && depth != "0") {
            for (c in storage.list(path)) {
                val cp = if (isRoot) "/${c.name}" else "$path/${c.name}"
                sb.append(propXml(req, cp, c, false))
            }
        }
        sb.append("</D:multistatus>")
        return HttpResponse.text(207, sb.toString(), "application/xml; charset=utf-8")
    }

    /** We can't store dead properties; report success so Windows stops complaining about timestamps. */
    private fun proppatch(req: HttpRequest, path: String): HttpResponse {
        storage.stat(path) ?: return HttpResponse(404)
        val body = req.body.readBytes().toString(Charsets.UTF_8)
        val props = Regex("<(?:[A-Za-z0-9]+:)?(Win32[A-Za-z]+|getlastmodified|creationdate)").findAll(body).map { it.groupValues[1] }.toSet()
        val sb = StringBuilder("<?xml version=\"1.0\" encoding=\"utf-8\"?><D:multistatus xmlns:D=\"DAV:\" xmlns:Z=\"urn:schemas-microsoft-com:\">")
        sb.append("<D:response><D:href>").append(esc(href(req, path, false))).append("</D:href><D:propstat><D:prop>")
        for (p in props) sb.append(if (p.startsWith("Win32")) "<Z:$p/>" else "<D:$p/>")
        sb.append("</D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response></D:multistatus>")
        return HttpResponse.text(207, sb.toString(), "application/xml; charset=utf-8")
    }

    private fun moveCopy(req: HttpRequest, path: String): HttpResponse {
        val dest = req.header("destination") ?: return HttpResponse(400)
        var dpath = try { URI(dest).rawPath } catch (_: Exception) { dest }
        dpath = decodePath(dpath)
        if (req.prefix.isNotEmpty()) dpath = dpath.removePrefix(req.prefix)
        if (!dpath.startsWith("/dav")) return HttpResponse(502)
        val to = SafStorage.normalize(dpath.removePrefix("/dav"))
        val overwrite = req.header("overwrite")?.uppercase() != "F"
        val existed = storage.stat(to) != null
        if (req.method == "MOVE") {
            storage.move(path, to, overwrite); nas.log(req, "Moved $path → $to")
        } else {
            storage.copy(path, to, overwrite)
        }
        return HttpResponse(if (existed) 204 else 201)
    }

    private fun lock(req: HttpRequest, path: String): HttpResponse {
        req.body.readBytes()
        var status = 200
        if (storage.stat(path) == null) {
            // Lock-null resource: clients (macOS) create the file right after.
            storage.openWrite(path, true).second.close()
            status = 201
        }
        val token = "opaquelocktoken:" + UUID.randomUUID()
        val xml = "<?xml version=\"1.0\" encoding=\"utf-8\"?><D:prop xmlns:D=\"DAV:\"><D:lockdiscovery><D:activelock>" +
            "<D:locktype><D:write/></D:locktype><D:lockscope><D:exclusive/></D:lockscope><D:depth>0</D:depth>" +
            "<D:timeout>Second-3600</D:timeout><D:locktoken><D:href>$token</D:href></D:locktoken>" +
            "<D:lockroot><D:href>${esc(href(req, path, false))}</D:href></D:lockroot>" +
            "</D:activelock></D:lockdiscovery></D:prop>"
        return HttpResponse.text(status, xml, "application/xml; charset=utf-8").header("Lock-Token", "<$token>")
    }
}
