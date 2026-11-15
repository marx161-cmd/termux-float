-- Touch (termux-float scope 2026-11-14): Termux turns a tap into a mouse click. Tap = highlight (the preview shows the
-- cover); tap the highlighted row again = open it (folder: go in; song: play in Float). Tapping the parent column goes
-- back (yazi default). Right click / long mouse = open at once.
function Entity:click(event, up)
	if up or event.is_middle then
		return
	end
	local h = cx.active.current.hovered
	if not event.is_right and h and h.url == self._file.url then
		ya.emit(self._file.cha.is_dir and "enter" or "open", {})
		return
	end
	ya.emit("reveal", { self._file.url })
	if event.is_right then
		ya.emit("open", {})
	end
end

-- YouTube Music folders (ytm-sync): an album/playlist/artist folder fills itself on the first visit; entering the
-- YouTube Music root refreshes the snapshot in the background when it is older than an hour.
local SYNC = "/data/data/com.termux/files/home/bin/ytm-sync"
local YTM = "/data/data/com.termux/files/home/ytm"
local function older_than(path, secs)
	local f = io.open(path, "r")
	if not f then return true end
	f:close()
	local p = io.popen("stat -c %Y " .. ya.quote(path))
	local t = p and tonumber(p:read("*l")) or 0
	if p then p:close() end
	return os.time() - t > secs
end
ps.sub("cd", function()
	local cwd = tostring(cx.active.current.cwd)
	if cwd:sub(1, #YTM) ~= YTM and not cwd:match("/music%-hub/YouTube Music") then return end
	local real = cwd:gsub("^.*/music%-hub/YouTube Music", YTM)
	local src = io.open(real .. "/.ytm-src", "r")
	if src then
		src:close()
		if not io.open(real .. "/.filled", "r") then
			ya.emit("shell", { SYNC .. " fill " .. ya.quote(real), orphan = true })
		end
	elseif real == YTM and older_than(YTM .. "/.synced", 3600) then
		ya.emit("shell", { SYNC, orphan = true })
	end
end)
