-- Cover preview for the music browser (termux-float scope 2026-11-14).
-- Local Music: a folder shows its hidden .cover.jpg, else the first subfolder's (artist folder = first album).
-- YouTube Music (~/ytm, ytm-sync): a folder's .thumb (cover URL) is downloaded to .cover.jpg on first preview; a song
-- stub (*.ytm, one JSON line) shows its own thumbnail, cached in ~/.cache/ytm-thumbs/<id>.jpg.
local M = {}
local HOME = os.getenv("HOME") or "/data/data/com.termux/files/home"

local function read(path)
	local f = io.open(path, "r")
	if not f then return nil end
	local s = f:read("*a")
	f:close()
	return s
end

-- bigger YT Music art: googleusercontent sizes are part of the URL ("=w120-h120-...")
local function big(url) return (url:gsub("=w%d+%-h%d+", "=w544-h544")) end

local function download(url, dest)
	local tmp = dest .. ".part"
	local st = Command("curl"):arg({ "-sfL", "--max-time", "15", "-o", tmp, big(url) }):status()
	if st and st.success then
		os.rename(tmp, dest)
		return true
	end
	os.remove(tmp)
	return false
end

local function own_cover(dir)
	local c = dir:join(".cover.jpg")
	if fs.cha(c) then return c end
	local t = read(tostring(dir:join(".thumb")))
	if t and #t > 8 and download(t:match("^%s*(.-)%s*$"), tostring(c)) then return c end
	return nil
end

local function stub_cover(path)
	local s = read(path)
	if not s then return nil end
	local id, thumb = s:match('"id":%s*"([^"]+)"'), s:match('"thumb":%s*"([^"]+)"')
	if not id or not thumb then return nil end
	local dest = HOME .. "/.cache/ytm-thumbs/" .. id .. ".jpg"
	if fs.cha(Url(dest)) then return Url(dest) end
	Command("mkdir"):arg({ "-p", HOME .. "/.cache/ytm-thumbs" }):status()
	return download(thumb, dest) and Url(dest) or nil
end

local function cover_in(dir)
	local own = own_cover(dir)
	if own then return own end
	local files = fs.read_dir(dir, { limit = 500 })
	if not files then return nil end
	table.sort(files, function(a, b) return a.name:lower() < b.name:lower() end)
	for _, f in ipairs(files) do                      -- first subfolder with a cover
		if f.cha.is_dir and f.name:sub(1, 1) ~= "." then
			local c = own_cover(f.url)
			if c then return c end
		end
	end
	for _, f in ipairs(files) do                      -- else the first song stub's cover
		if f.name:match("%.ytm$") then return stub_cover(tostring(f.url)) end
	end
	return nil
end

function M:peek(job)
	local c
	if job.file.cha.is_dir then
		c = cover_in(job.file.url)
	elseif tostring(job.file.url):match("%.ytm$") then
		c = stub_cover(tostring(job.file.url))
	else
		local p = job.file.url.parent
		c = p and cover_in(p)
	end
	if not c then
		return ya.preview_widget(job, ui.Text("no cover"):area(job.area):align(ui.Align.CENTER))
	end
	local _, err = ya.image_show(c, job.area)
	ya.preview_widget(job, err)
end

function M:seek() end

return M
