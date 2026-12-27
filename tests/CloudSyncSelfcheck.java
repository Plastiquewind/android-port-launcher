package port.launcher;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** CloudSync against a pretended cloud and two devices in temporary folders. */
final class CloudSyncSelfcheck {
    private static int checks, failures, number;
    private static File root;

    private static void check(boolean condition, String what) {
        ++checks;
        if (!condition) { ++failures; System.out.println("FAIL " + what); }
    }

    /** Files by cloud name; fails when told to. */
    private static final class FakeCloud implements CloudSync.Cloud {
        final Map<String, byte[]> files = new TreeMap<>();
        final Map<String, Long> times = new TreeMap<>();
        int sends, failAfterSent = -1;
        boolean failDownload, wrongDownload;
        Runnable afterList;

        void put(String name, String text, long time) {
            files.put(name, text.getBytes(StandardCharsets.UTF_8));
            times.put(name, time);
        }
        String text(String name) { return files.containsKey(name) ? new String(files.get(name), StandardCharsets.UTF_8) : null; }

        @Override public List<CloudSync.Entry> list() {
            List<CloudSync.Entry> list = new ArrayList<>();
            for (Map.Entry<String, byte[]> f : files.entrySet())
                list.add(new CloudSync.Entry(f.getKey(), CloudSync.sha(f.getValue()), f.getValue().length, times.get(f.getKey())));
            Runnable then = afterList;
            afterList = null;
            if (then != null) then.run();
            return list;
        }
        @Override public void download(CloudSync.Entry entry, File to) throws IOException {
            if (failDownload) throw new IOException("connection lost");
            Files.write(to.toPath(), wrongDownload ? new byte[] {1} : files.get(entry.name));
        }
        @Override public void send(Map<String, File> up, List<String> deleted, CloudSync.Sent sent) throws IOException {
            ++sends;
            int n = 0;
            for (Map.Entry<String, File> f : up.entrySet()) {
                if (n++ == failAfterSent) throw new IOException("connection lost");
                files.put(f.getKey(), Files.readAllBytes(f.getValue().toPath()));
                times.put(f.getKey(), f.getValue().lastModified());
                sent.done(f.getKey());
            }
            for (String name : deleted) { files.remove(name); times.remove(name); sent.done(name); }
        }
    }

    private static final class Device {
        final File base = new File(root, "device" + ++number), saves = new File(base, "saves"), state = new File(base, "state");
        final CloudSync sync = new CloudSync(saves, state, "sync");
        String account = "1";
        long now = System.currentTimeMillis();
        CloudSync.Gate gate = CloudSync.Step::run;

        Device() { state.mkdirs(); }
        void save(String name, String text, long time) throws IOException {
            saves.mkdirs();
            Files.write(new File(saves, name).toPath(), text.getBytes(StandardCharsets.UTF_8));
            new File(saves, name).setLastModified(time);
        }
        String read(String name) throws IOException { return text(new File(saves, name)); }
        void delete(String name) { new File(saves, name).delete(); }
        CloudSync.Result full(FakeCloud cloud) throws Exception { return sync.run(cloud, gate, account, "Name" + account, true, null); }
        CloudSync.Result before(FakeCloud cloud) throws Exception { return sync.run(cloud, gate, account, "Name" + account, false, null); }
        CloudSync.Result choose(FakeCloud cloud, boolean send, CloudSync.Choice c) throws Exception {
            return sync.run(cloud, gate, account, "Name" + account, send, c);
        }
        void play() { sync.starting(now += 1000); }
        boolean fails(FakeCloud cloud) throws Exception {
            try { full(cloud); return false; } catch (IOException expected) { return true; }
        }
        /** The kept copies of a file, whatever their folder. */
        List<String> kept(String kind, String name) throws IOException {
            List<String> found = new ArrayList<>();
            find(new File(saves.getPath() + kind), name, found);
            return found;
        }
        private void find(File dir, String name, List<String> found) throws IOException {
            File[] all = dir.listFiles();
            if (all != null) for (File f : all) if (f.isDirectory()) find(f, name, found); else if (f.getName().equals(name)) found.add(text(f));
        }
    }

    private static String text(File file) throws IOException {
        return file.isFile() ? new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8) : null;
    }

    /** Checks and failures. */
    static int[] run(File folder) throws Exception {
        root = folder;
        oneSide();
        conflicts();
        deletions();
        choiceAndNames();
        accounts();
        faults();
        return new int[] {checks, failures};
    }

    private static final long T = 1700000000000L;

    private static void oneSide() throws Exception {
        FakeCloud cloud = new FakeCloud();
        Device a = new Device(), b = new Device();
        check(a.full(cloud).outcome == CloudSync.Outcome.SAME && cloud.sends == 0, "nothing on either side");
        a.save("s0", "one", T);
        a.save("s1.tmp-5", "half", T);
        check(a.before(cloud).outcome == CloudSync.Outcome.SAME && cloud.files.isEmpty(), "before the game nothing is sent");
        check(a.sync.status().unsent, "and the card knows it");
        a.full(cloud);
        check("one".equals(cloud.text("s0")) && cloud.files.size() == 1 && cloud.times.get("s0") == T, "a new save is sent with its time; half-written files are not");
        check(!a.sync.status().unsent && a.sync.status().time > 0, "all sent");
        b.before(cloud);
        check("one".equals(b.read("s0")) && new File(b.saves, "s0").lastModified() == T, "the other device gets it with its time");
        b.play();
        check(b.sync.played() && b.sync.status().unsent, "played since the last sync");
        check(!b.sync.changed(), "a game that saved nothing has nothing to tell of");
        check(b.sync.justStarted(b.now + 1000) && !b.sync.justStarted(b.now + 60000) && !b.sync.justStarted(b.now - 1000), "just started");
        b.save("s0", "two", T - 5000);
        check(b.sync.changed(), "one that saved has");
        b.full(cloud);
        check("two".equals(cloud.text("s0")) && !b.sync.played(), "a changed save is sent even when its clock runs behind");
        a.before(cloud);
        check("two".equals(a.read("s0")) && a.kept(CloudSync.BACKUP, "s0").contains("one"), "an unchanged save is replaced, with a backup");
        int sends = cloud.sends;
        a.full(cloud);
        check(cloud.sends == sends, "a second run sends nothing");
        for (int i = 0; i < 5; ++i) { cloud.put("s0", "round" + i, T + i); a.before(cloud); }
        check(a.kept(CloudSync.BACKUP, "s0").size() == 3 && a.kept(CloudSync.BACKUP, "s0").contains("round3"), "the newest three backups stay");
        new File(a.saves.getPath() + CloudSync.BACKUP, "20990101-000000-000").mkdirs();
        cloud.put("s0", "clock set back", T);
        a.before(cloud);
        check(a.kept(CloudSync.BACKUP, "s0").contains("round4"), "the newest backup stays when the clock was set back");
        cloud.put("dir/x:y", "named", T);
        a.full(cloud);
        check("named".equals(a.read("dir_x_y")), "a cloud name becomes a flat file name");
        a.save("dir_x_y", "changed", T);
        a.full(cloud);
        check("changed".equals(cloud.text("dir/x:y")) && !cloud.files.containsKey("dir_x_y"), "and is sent back under its own name");
        check(!new File(a.saves.getPath() + CloudSync.STAGING).exists(), "nothing temporary stays");
    }

    private static Device disagree(FakeCloud cloud) throws Exception {
        Device a = new Device();
        a.save("p", "p0", T);
        a.save("s0", "s0", T);
        a.full(cloud);
        cloud.put("p", "p-pc", T + 1000);
        a.save("p", "p-phone", T + 9000);
        a.save("s0", "s-phone", T + 8000);
        cloud.put("new", "from pc", T);
        return a;
    }

    private static void conflicts() throws Exception {
        FakeCloud cloud = new FakeCloud();
        Device a = disagree(cloud);
        int sends = cloud.sends;
        CloudSync.Result r = a.full(cloud);
        check(r.outcome == CloudSync.Outcome.CONFLICT && r.device.names.toString().equals("[p, s0]") && r.steam.names.toString().equals("[new, p]"),
            "both sides changed: " + r.device.names + r.steam.names);
        check(r.device.time == T + 9000 && r.steam.time == T + 1000, "with the time of each side");
        check("p-phone".equals(a.read("p")) && a.read("new") == null && "p-pc".equals(cloud.text("p")) && cloud.sends == sends, "nothing moves before the choice");
        check(a.sync.status().undecided, "the card remembers it");
        a.choose(cloud, true, CloudSync.Choice.DEVICE);
        check("p-phone".equals(cloud.text("p")) && "s-phone".equals(cloud.text("s0")) && "from pc".equals(a.read("new")), "this device's saves for all");
        check(a.kept(CloudSync.KEPT, "p").toString().equals("[p-pc]") && !a.sync.status().undecided, "the cloud's save is kept here");

        cloud = new FakeCloud();
        a = disagree(cloud);
        a.choose(cloud, true, CloudSync.Choice.STEAM);
        check("p-pc".equals(a.read("p")) && "s0".equals(a.read("s0")) && "s0".equals(cloud.text("s0")), "the cloud's saves for all, also where only this device changed");
        check(a.kept(CloudSync.KEPT, "p").contains("p-phone") && a.kept(CloudSync.KEPT, "s0").contains("s-phone"), "this device's saves are kept");

        cloud = new FakeCloud();
        a = disagree(cloud);
        sends = cloud.sends;
        a.choose(cloud, false, CloudSync.Choice.DEVICE);
        check(cloud.sends == sends && "p-phone".equals(a.read("p")) && a.sync.status().unsent, "chosen before the game: sent after it");
        a.play();
        a.save("p", "p-later", T + 20000);
        check(a.full(cloud).outcome == CloudSync.Outcome.SAME && "p-later".equals(cloud.text("p")), "without asking again");

        cloud = new FakeCloud();
        a = disagree(cloud);
        a.save("only here", "x", T);
        a.full(cloud);
        cloud.failAfterSent = 0;
        try { a.choose(cloud, true, CloudSync.Choice.STEAM); check(false, "the sending fails"); } catch (IOException expected) { }
        check("p-pc".equals(a.read("p")) && !a.sync.status().undecided && a.sync.status().unsent, "a choice that was carried out is not asked again when only the sending fails");

        cloud = new FakeCloud();
        cloud.put("p", "pc", T);
        a = new Device();
        a.save("p", "phone", T);
        check(a.full(cloud).outcome == CloudSync.Outcome.CONFLICT, "the first sync with different saves asks");
        a.save("p", "pc", T);
        check(a.full(cloud).outcome == CloudSync.Outcome.SAME && cloud.sends == 0, "the same content does not");
        a.choose(cloud, true, CloudSync.Choice.STEAM);
        check("pc".equals(a.read("p")), "a choice that is no longer needed changes nothing");
    }

    private static void deletions() throws Exception {
        FakeCloud cloud = new FakeCloud();
        Device a = new Device();
        a.save("s0", "zero", T);
        a.save("s1", "one", T);
        a.full(cloud);
        a.delete("s1");
        a.full(cloud);
        check("one".equals(a.read("s1")) && cloud.files.size() == 2, "a save that vanished outside the game comes back");
        a.play();
        a.delete("s1");
        check(a.sync.changed(), "a save the game deleted is something to tell of");
        a.full(cloud);
        check(!a.sync.changed(), "until it is sent");
        check(cloud.text("s1") == null && a.read("s1") == null && a.kept(CloudSync.KEPT, "s1").contains("one"), "one the game deleted goes, with a copy here");
        a.save("s1", "one", T);
        a.full(cloud);
        a.play();
        a.delete("s1");
        a.play();
        a.full(cloud);
        check(cloud.text("s1") == null, "a deletion not sent yet survives another game");
        a.save("s1", "one", T);
        a.full(cloud);
        a.play();
        a.delete("s1");
        cloud.put("s1", "newer", T + 1);
        a.full(cloud);
        check("newer".equals(a.read("s1")), "a save changed elsewhere is not deleted");
        a.play();
        a.delete("s0");
        a.delete("s1");
        a.full(cloud);
        check(cloud.files.size() == 2 && "zero".equals(a.read("s0")), "an emptied folder deletes nothing");
        a.play();
        a.delete("s0");
        a.delete("s1");
        a.saves.delete();
        a.full(cloud);
        check(cloud.files.size() == 2 && "zero".equals(a.read("s0")), "nor does a missing one");
        cloud.files.clear();
        a.full(cloud);
        check("zero".equals(a.read("s0")) && cloud.files.isEmpty(), "an empty cloud deletes nothing here");
        a.save("s0", "again", T);
        a.full(cloud);
        check("again".equals(cloud.text("s0")), "a later change is sent");
    }

    private static void choiceAndNames() throws Exception {
        for (CloudSync.Choice choice : CloudSync.Choice.values()) {
            FakeCloud cloud = new FakeCloud();
            Device a = new Device();
            a.save("p", "p0", T);
            a.save("s1", "one", T);
            a.full(cloud);
            a.play();
            a.delete("s1");
            a.save("p", "phone", T);
            cloud.put("p", "pc", T);
            check(a.full(cloud).outcome == CloudSync.Outcome.CONFLICT && cloud.text("s1") != null, "a deletion waits for the choice");
            a.choose(cloud, true, choice);
            if (choice == CloudSync.Choice.STEAM) check("one".equals(a.read("s1")) && "one".equals(cloud.text("s1")), "the cloud's saves: all of them come back");
            else check(cloud.text("s1") == null && a.kept(CloudSync.KEPT, "s1").contains("one"), "this device's saves: what the game deleted goes");
        }
        FakeCloud cloud = new FakeCloud();
        Device a = new Device();
        for (String name : new String[] {"steam", "send", "in"}) { a.save(name, "mine", T); cloud.put(name, "theirs", T); }
        cloud.put("x.tmp-1", "half", T);
        a.choose(cloud, true, CloudSync.Choice.DEVICE);
        check("mine".equals(cloud.text("steam")) && a.kept(CloudSync.KEPT, "send").contains("theirs"), "saves may be called like the working folders");
        check(a.read("x.tmp-1") == null && a.full(cloud).outcome == CloudSync.Outcome.SAME, "a name the host writes under is no save");
    }

    private static void accounts() throws Exception {
        FakeCloud first = new FakeCloud(), second = new FakeCloud(), empty = new FakeCloud();
        second.put("s0", "second", T);
        for (CloudSync.Choice choice : CloudSync.Choice.values()) {
            Device a = new Device();
            a.save("s0", "mine", T);
            a.save("s1", "mine too", T);
            a.full(first);
            a.account = "2";
            CloudSync.Result r = a.full(second);
            check(r.outcome == CloudSync.Outcome.OTHER_ACCOUNT && "Name1".equals(r.before) && second.sends == 0, "another account is asked about");
            check(a.before(empty).outcome == CloudSync.Outcome.OTHER_ACCOUNT && empty.sends == 0, "also when its cloud is empty");
            check(a.choose(empty, true, CloudSync.Choice.STEAM).outcome == CloudSync.Outcome.OTHER_ACCOUNT && "mine".equals(a.read("s0")),
                "an empty cloud cannot be chosen");
            FakeCloud target = new FakeCloud();
            target.put("s0", "second", T);
            a.choose(target, true, choice);
            if (choice == CloudSync.Choice.STEAM)
                check("second".equals(a.read("s0")) && a.read("s1") == null && a.kept(CloudSync.KEPT, "s1").contains("mine too")
                    && target.files.size() == 1, "its saves: the others are kept beside, not sent");
            else check("mine".equals(target.text("s0")) && "mine too".equals(target.text("s1")) && a.kept(CloudSync.KEPT, "s0").contains("second"),
                "this device's saves: its own are kept beside");
            check(a.full(target).outcome == CloudSync.Outcome.SAME, "asked once");
        }
        Device a = new Device();
        a.save("s0", "mine", T);
        a.full(first = new FakeCloud());
        a.sync.signedOut();
        a.account = "2";
        CloudSync.Result r = a.full(second);
        check(r.outcome == CloudSync.Outcome.OTHER_ACCOUNT && r.before.isEmpty(), "after signing out the account before has no name but is still another one");
        a.account = "1";
        a.save("s0", "changed", T);
        check(a.full(first).outcome == CloudSync.Outcome.SAME && "changed".equals(first.text("s0")), "the same account goes on where it was");
        String record = text(new File(a.state, "sync.properties"));
        check(!record.contains("account=1"), "the account's number is not in the record");
    }

    private static void faults() throws Exception {
        FakeCloud cloud = new FakeCloud();
        Device a = new Device();
        a.save("s0", "zero", T);
        a.save("s1", "one", T);
        a.full(cloud);
        cloud.put("s0", "zero-pc", T);
        cloud.failDownload = true;
        check(a.fails(cloud) && "zero".equals(a.read("s0")), "a lost connection changes nothing");
        cloud.failDownload = false;
        cloud.wrongDownload = true;
        check(a.fails(cloud) && "zero".equals(a.read("s0")), "nor does a wrong download");
        cloud.wrongDownload = false;
        a.gate = step -> { throw new IOException("stopped"); };
        check(a.fails(cloud) && "zero".equals(a.read("s0")), "nor does a run that was stopped");
        a.gate = CloudSync.Step::run;
        Device same = a;
        cloud.afterList = () -> { try { same.save("s0", "while syncing", T); } catch (IOException e) { throw new IllegalStateException(e); } };
        check(a.full(cloud).outcome == CloudSync.Outcome.CONFLICT && "while syncing".equals(a.read("s0")), "a save made after the listing is compared");
        a.save("s0", "zero", T);
        a.gate = step -> { same.save("s0", "at the last moment", T); step.run(); };
        check(a.fails(cloud) && "at the last moment".equals(a.read("s0")), "a save made during the download is not replaced");
        a.gate = CloudSync.Step::run;
        a.save("s0", "zero", T);
        a.full(cloud);
        check("zero-pc".equals(a.read("s0")), "the next run goes on");

        a.play();
        int[] steps = {0};
        a.gate = step -> { if (++steps[0] > 1) throw new IOException("stopped"); step.run(); };
        check(a.fails(cloud) && a.sync.played(), "a run stopped at its end does not count the game as synced");
        a.gate = CloudSync.Step::run;
        a.save("s0", "A", T);
        a.save("s1", "B", T);
        cloud.failAfterSent = 1;
        check(a.fails(cloud) && a.sync.status().unsent, "an upload cut in the middle");
        cloud.failAfterSent = -1;
        check(a.full(cloud).outcome == CloudSync.Outcome.SAME && "A".equals(cloud.text("s0")) && "B".equals(cloud.text("s1")), "is completed by the next run");
        a.save("s0", "C", T);
        cloud.afterList = () -> cloud.put("s0", "pc in between", T);
        int sends = cloud.sends;
        check(a.fails(cloud) && cloud.sends == sends, "a cloud that changes meanwhile is not overwritten");
        check(a.full(cloud).outcome == CloudSync.Outcome.CONFLICT, "but asked about");
    }

    private CloudSyncSelfcheck() { }
}
