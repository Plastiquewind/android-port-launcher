package port.launcher;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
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
        CloudSync.Fetching fetching = new CloudSync.Fetching();
        boolean failDownload, wrongDownload;
        Runnable afterList, duringSend;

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
        @Override public void fetching(long total) { fetching.begin(total); }
        @Override public void download(CloudSync.Entry entry, File to) throws IOException {
            if (failDownload) throw new IOException("connection lost");
            fetching.add(entry.size);
            Files.write(to.toPath(), wrongDownload ? new byte[] {1} : files.get(entry.name));
        }
        @Override public void send(Map<String, File> up, List<String> deleted, CloudSync.Sent sent) throws IOException {
            ++sends;
            if (duringSend != null) duringSend.run();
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
        final CloudSync sync = new CloudSync(SaveFiles.flat(saves), state, "sync");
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
        inGame();
        otherFolder();
        lostAndReplaced();
        progress();
        addOn();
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

    private static final String PC = "%GameInstall%";

    /** Saves in the game's own folder, as Steam keeps them in step on the PC by itself. */
    private static final class InGame {
        final File base = new File(root, "ingame" + ++number), state = new File(base, "state");
        File game = new File(base, "game");
        List<String> patterns = Arrays.asList("Saves/*.sav", "Bin/Slots.ini");
        long now = System.currentTimeMillis();

        InGame() throws IOException {
            state.mkdirs();
            save("Bin/Game.ini", "settings", T);
        }
        CloudSync sync() { return new CloudSync(SaveFiles.inGame(game, new File(base, "copies"), PC, patterns), state, "sync"); }
        void save(String path, String text, long time) throws IOException {
            File file = new File(game, path);
            file.getParentFile().mkdirs();
            Files.write(file.toPath(), text.getBytes(StandardCharsets.UTF_8));
            file.setLastModified(time);
        }
        String read(String path) throws IOException { return text(new File(game, path)); }
        CloudSync.Result full(FakeCloud cloud) throws Exception { return choose(cloud, null); }
        CloudSync.Result choose(FakeCloud cloud, CloudSync.Choice c) throws Exception { return sync().run(cloud, CloudSync.Step::run, "1", "Name", true, c); }
        void play() { sync().starting(now += 1000); }
        /** The files of the newest copy. */
        List<String> copy(String kind, String part) {
            File[] all = new File(base, "copies" + kind).listFiles();
            if (all == null) return new ArrayList<>();
            Arrays.sort(all);
            String[] names = new File(all[all.length - 1], part).list();
            Arrays.sort(names);
            return Arrays.asList(names);
        }
    }

    private static void inGame() throws Exception {
        FakeCloud cloud = new FakeCloud();
        cloud.put(PC + "Saves/Slot1.sav", "one", T);
        cloud.put(PC + "Saves/Slot2.sav", "two", T);
        cloud.put(PC + "Bin/Slots.ini", "1,2", T);
        cloud.put("%LinuxHome%.game/Saves/Slot1.sav", "another system's", T);
        cloud.put(PC + "Saves/notes.txt", "no save", T);
        cloud.put(PC + "Saves/deep/Slot3.sav", "too deep", T);
        cloud.put(PC + "../Slot9.sav", "outside", T);
        cloud.put(PC + "Saves/..sav", "hidden", T);
        cloud.put("Slot4.sav", "of Remote Storage", T);
        int others = 6;
        InGame a = new InGame();
        check(a.full(cloud).outcome == CloudSync.Outcome.SAME && cloud.sends == 0, "saves that only the cloud has are fetched");
        check("one".equals(a.read("Saves/Slot1.sav")) && "two".equals(a.read("Saves/Slot2.sav")) && "1,2".equals(a.read("Bin/Slots.ini")), "each into its folder");
        check(new File(a.game, "Saves/Slot1.sav").lastModified() == T && new File(a.game, "Saves").list().length == 2
            && new File(a.game, "Bin").list().length == 2 && a.game.list().length == 3 && new File(a.game, "SteamCloud.id").isFile() && "settings".equals(a.read("Bin/Game.ini")), "and nothing else");
        a.play();
        a.save("Saves/Slot3.sav", "three", T);
        a.save("Saves/Slot1.sav", "one more", T);
        a.save("Saves/Slot5.sav.tmp-1", "half", T);
        a.save("Bin/Slots.ini", "1,2,3", T);
        a.save("Bin/Game.ini", "other settings", T);
        check(a.sync().changed() && a.sync().status().unsent, "the game saved");
        a.full(cloud);
        check("three".equals(cloud.text(PC + "Saves/Slot3.sav")) && "one more".equals(cloud.text(PC + "Saves/Slot1.sav")) && "1,2,3".equals(cloud.text(PC + "Bin/Slots.ini"))
            && cloud.files.size() == 4 + others, "only saves are sent, under the names of the PC");
        a.play();
        new File(a.game, "Saves/Slot2.sav").delete();
        a.full(cloud);
        check(cloud.text(PC + "Saves/Slot2.sav") == null && a.copy(CloudSync.KEPT, "steam").toString().equals("[saves+slot2.sav]"), "one the game deleted goes, with a copy");
        cloud.put(PC + "Saves/Slot1.sav", "from the pc", T);
        a.full(cloud);
        check("from the pc".equals(a.read("Saves/Slot1.sav")) && a.copy(CloudSync.BACKUP, "").toString().equals("[saves+slot1.sav]"), "what a download replaces is kept, not every save");

        cloud.put(PC + "Bin/Slots.ini", "pc", T + 1);
        a.save("Bin/Slots.ini", "phone", T + 2);
        a.save("Saves/Slot3.sav", "phone's three", T + 3);
        CloudSync.Result r = a.full(cloud);
        check(r.outcome == CloudSync.Outcome.CONFLICT && r.device.names.toString().equals("[Slot3.sav, Slots.ini]") && r.steam.names.toString().equals("[Slots.ini]")
            && r.device.time == T + 3, "the question names the files: " + r.device.names + r.steam.names);
        a.choose(cloud, CloudSync.Choice.STEAM);
        check("pc".equals(a.read("Bin/Slots.ini")) && "three".equals(a.read("Saves/Slot3.sav")), "the choice covers the list and the saves");

        /* Another PC spells the names in another way; Windows does not care. */
        cloud = new FakeCloud();
        cloud.put(PC + "saves/SLOT1.SAV", "pc", T);
        a = new InGame();
        a.save("SAVES/Slot1.sav", "pc", T);
        check(a.full(cloud).outcome == CloudSync.Outcome.SAME, "case does not count");
        a.save("SAVES/Slot1.sav", "phone", T);
        a.full(cloud);
        check(cloud.files.size() == 1 && "phone".equals(cloud.text(PC + "saves/SLOT1.SAV")), "a file goes back under the name it has");
        cloud.put(PC + "saves/SLOT1.SAV", "pc again", T);
        cloud.put(PC + "saves\\Slot2.sav", "two", T);
        a.full(cloud);
        check(new File(a.game, "SAVES").list().length == 2 && "pc again".equals(a.read("SAVES/Slot1.sav")) && "two".equals(a.read("SAVES/Slot2.sav")), "and into the folder that is there");
    }

    /** The player chooses another folder for the game. */
    private static void otherFolder() throws Exception {
        FakeCloud cloud = new FakeCloud();
        InGame a = new InGame();
        a.save("Saves/Slot1.sav", "one", T);
        a.save("Saves/Slot2.sav", "two", T);
        a.full(cloud);
        a.play();
        a.game = new File(a.base, "second");
        a.save("Saves/Slot1.sav", "one", T);
        check(a.sync().changed(), "another folder's saves are something new");
        check(a.full(cloud).outcome == CloudSync.Outcome.SAME && cloud.files.size() == 2 && "two".equals(a.read("Saves/Slot2.sav")),
            "a save that the other folder does not have was not deleted by the game");
        a.play();
        a.game = new File(a.base, "third");
        a.save("Saves/Slot1.sav", "older", T);
        a.play();
        int sends = cloud.sends;
        check(a.full(cloud).outcome == CloudSync.Outcome.CONFLICT && cloud.sends == sends && "one".equals(cloud.text(PC + "Saves/Slot1.sav")),
            "a different save in another folder is asked about, not sent over the cloud's");
        a.choose(cloud, CloudSync.Choice.STEAM);
        check("one".equals(a.read("Saves/Slot1.sav")) && "two".equals(a.read("Saves/Slot2.sav")) && a.full(cloud).outcome == CloudSync.Outcome.SAME, "and settled by the choice");
    }

    /** Saves that go away without the game having deleted them, and a game that is put into the same folder anew. */
    private static void lostAndReplaced() throws Exception {
        FakeCloud cloud = new FakeCloud();
        InGame a = new InGame();
        a.save("Saves/Slot1.sav", "new progress", T);
        a.save("Saves/Slot2.sav", "two", T);
        a.save("Bin/Slots.ini", "1,2", T);
        a.full(cloud);
        a.play();
        new File(a.game, "Saves/Slot1.sav").delete();
        new File(a.game, "Saves/Slot2.sav").delete();
        new File(a.game, "Saves").delete();
        check(!a.sync().changed(), "a lost folder is no work of the game");
        a.full(cloud);
        check(cloud.files.size() == 3 && "two".equals(a.read("Saves/Slot2.sav")), "its saves come back, though the list was still there");
        a.play();
        new File(a.game, "Bin/Slots.ini").delete();
        a.full(cloud);
        check("1,2".equals(a.read("Bin/Slots.ini")), "so does a list that is alone in its folder");

        for (CloudSync.Choice choice : CloudSync.Choice.values()) {
            a.play();
            File old = new File(a.base, "old" + choice);
            check(a.game.renameTo(old), "the import moves the old folder away");
            a.save("Saves/Slot1.sav", "old progress", T - 1000);
            int sends = cloud.sends;
            check(a.full(cloud).outcome == CloudSync.Outcome.CONFLICT && cloud.sends == sends && "new progress".equals(cloud.text(PC + "Saves/Slot1.sav"))
                && cloud.files.size() == 3, "an older save that comes with the game does not go over the cloud's");
            if (choice == CloudSync.Choice.DEVICE) {
                a.choose(cloud, choice);
                check("old progress".equals(cloud.text(PC + "Saves/Slot1.sav")) && a.copy(CloudSync.KEPT, "steam").toString().equals("[saves+slot1.sav]"),
                    "unless the player wants that, with a copy outside the game's folder");
                a.save("Saves/Slot1.sav", "new progress", T);
                a.full(cloud);
            } else a.choose(cloud, choice);
        }
        a.play();
        check(a.full(cloud).outcome == CloudSync.Outcome.SAME, "asked once");

        /* A copy of the whole folder, mark included, comes back after more was played. */
        File backup = new File(a.base, "backup");
        for (String folder : new String[] {"Saves", "Bin"}) new File(backup, folder).mkdirs();
        for (String path : new String[] {"SteamCloud.id", "Saves/Slot1.sav", "Saves/Slot2.sav", "Bin/Slots.ini"})
            Files.copy(new File(a.game, path).toPath(), new File(backup, path).toPath());
        a.play();
        a.save("Saves/Slot1.sav", "played on", T);
        a.full(cloud);
        check("played on".equals(cloud.text(PC + "Saves/Slot1.sav")), "one folder, marked again and again, is one place");
        check(a.game.renameTo(new File(a.base, "newer")) && backup.renameTo(a.game), "the copy goes back");
        int before = cloud.sends;
        check(a.full(cloud).outcome == CloudSync.Outcome.CONFLICT && cloud.sends == before && "played on".equals(cloud.text(PC + "Saves/Slot1.sav")),
            "older saves of a copied folder do not go over the cloud's");
        a.choose(cloud, CloudSync.Choice.STEAM);
        check("played on".equals(a.read("Saves/Slot1.sav")), "and the newer ones can be had back");

        /* The game starts while saves are on their way, from this folder or another one. */
        for (boolean another : new boolean[] {false, true}) {
            InGame b = new InGame();
            FakeCloud slow = new FakeCloud();
            b.save("Saves/Slot1.sav", "one", T);
            b.full(slow);
            b.save("Saves/Slot1.sav", "newer", T);
            CloudSync sending = b.sync();
            slow.duringSend = () -> {
                try {
                    if (another) { b.game = new File(b.base, "other"); b.save("Saves/Slot1.sav", "older", T); }
                    b.play();
                } catch (IOException e) { throw new IllegalStateException(e); }
            };
            /* The run was left when the game started: nothing passes its gate after that. */
            boolean[] left = {false};
            try {
                sending.run(slow, step -> { if (left[0]) throw new IOException("left"); step.run(); left[0] = true; }, "1", "Name", true, null);
                check(false, "a run that was left ends early");
            } catch (IOException e) { check("left".equals(e.getMessage()), "left: " + e.getMessage()); }
            slow.duringSend = null;
            check("newer".equals(slow.text(PC + "Saves/Slot1.sav")), "what is on its way arrives");
            if (!another) b.save("Saves/Slot1.sav", "newest", T);
            check(b.full(slow).outcome == (another ? CloudSync.Outcome.CONFLICT : CloudSync.Outcome.SAME)
                && (another ? "newer" : "newest").equals(slow.text(PC + "Saves/Slot1.sav")), "its record is not taken for the other folder's");
        }

        /* A port that changes its mind about where the saves are. */
        Device flat = new Device();
        flat.save("s0", "zero", T);
        State.update(flat.state, "sync", values -> values.setProperty("place", "/somewhere|x"));
        flat.full(cloud = new FakeCloud());
        flat.save("s0", "one", T);
        check(flat.full(cloud).outcome == CloudSync.Outcome.SAME && "one".equals(cloud.text("s0")), "the mark of another place goes");
    }

    /** What the window before the game shows, and how long it waits. */
    private static void progress() throws Exception {
        FakeCloud cloud = new FakeCloud();
        cloud.put(PC + "Saves/Slot1.sav", "12345", T);
        cloud.put(PC + "Saves/Slot2.sav", "123", T);
        cloud.put(PC + "Saves/notes.txt", "not fetched", T);
        InGame a = new InGame();
        check(!cloud.fetching.advanced(), "nothing to wait for before a download");
        a.full(cloud);
        check(cloud.fetching.total() == 8 && cloud.fetching.done() == 8, "the size of what is fetched, and nothing else");
        check(cloud.fetching.advanced() && !cloud.fetching.advanced(), "waiting goes on only while something arrives");
        cloud.fetching = new CloudSync.Fetching();
        a.full(cloud);
        check(cloud.fetching.total() == 0, "no download, no numbers");
        cloud.put(PC + "Saves/Slot1.sav", "cloud", T);
        a.save("Saves/Slot1.sav", "device", T);
        a.choose(cloud, CloudSync.Choice.DEVICE);
        check(cloud.fetching.total() == 5 && cloud.fetching.done() == 5, "the copy of a save that loses counts too");
        cloud.fetching.add(100);
        check(cloud.fetching.done() == 5, "never more than all of it");
    }

    /** An add-on with saves of its own, in a folder of the game that may not be there. */
    private static void addOn() throws Exception {
        List<String> both = Arrays.asList("Saves/*.sav", "Bin/Slots.ini", "The Island/Saves/*.sav", "The Island/Bin/Slots.ini");
        FakeCloud cloud = new FakeCloud();
        InGame a = new InGame();
        a.patterns = both;
        a.save("Saves/Slot1.sav", "game", T);
        a.save("Bin/Slots.ini", "1", T);
        a.full(cloud);
        a.save("The Island/Saves/Slot1.sav", "island", T);
        a.save("The Island/Bin/Slots.ini", "i1", T);
        a.save("The Island/Bin/Game.ini", "settings", T);
        a.full(cloud);
        check(cloud.files.size() == 4 && "game".equals(cloud.text(PC + "Saves/Slot1.sav")) && "island".equals(cloud.text(PC + "The Island/Saves/Slot1.sav")),
            "saves of one name in two folders stay apart");

        InGame b = new InGame();
        b.patterns = both;
        b.full(cloud);
        check("island".equals(b.read("The Island/Saves/Slot1.sav")) && "game".equals(b.read("Saves/Slot1.sav")), "they come to a device without the add-on");

        for (String path : new String[] {"Saves/Slot1.sav", "The Island/Saves/Slot1.sav"}) {
            cloud.put(PC + path, "cloud", T + 1);
            a.save(path, "device", T + 2);
        }
        CloudSync.Result r = a.full(cloud);
        check(r.outcome == CloudSync.Outcome.CONFLICT && r.device.names.toString().equals("[Slot1.sav, Slot1.sav (The Island)]")
            && r.steam.names.equals(r.device.names), "the question tells them apart: " + r.device.names + r.steam.names);
        a.choose(cloud, CloudSync.Choice.DEVICE);

        /* The add-on is deleted between two plays, once with its saves left and once without them. */
        a.play();
        new File(a.game, "The Island/Bin/Game.ini").delete();
        a.full(cloud);
        check(cloud.files.size() == 4, "nothing goes from the cloud while the saves stay");
        a.play();
        for (String path : new String[] {"Saves/Slot1.sav", "Bin/Slots.ini", "Saves", "Bin", ""}) new File(a.game, "The Island/" + path).delete();
        a.full(cloud);
        check(cloud.files.size() == 4 && "device".equals(a.read("The Island/Saves/Slot1.sav")), "nor when they go with it");
    }

    private CloudSyncSelfcheck() { }
}
