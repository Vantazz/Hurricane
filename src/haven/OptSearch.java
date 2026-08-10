/*
 *  Hurricane addition: search box for jumping straight to any setting
 *  inside OptWnd (Options), instead of digging through every tab.
 */

package haven;

import java.util.*;

public class OptSearch extends Window {
    private final OptWnd opts;
    private final TextEntry sbox;
    private final Results rls;
    private List<Entry> all = Collections.emptyList();
    private List<Entry> filtered = Collections.emptyList();
    private boolean built = false;

    public class Entry {
	public final String label;
	public final OptWnd.Panel panel;

	Entry(String label, OptWnd.Panel panel) {
	    this.label = label;
	    this.panel = panel;
	}
    }

    public static final Text.Foundry elf = CharWnd.attrf;
    public static final int elh = elf.height() + UI.scale(4);

    public class Results extends SListBox<Entry, Widget> {
	private Results(Coord sz) {
	    super(sz, elh);
	}

	protected List<Entry> items() {return(filtered);}

	protected Widget makeitem(Entry el, int idx, Coord sz) {
	    return(new ItemWidget<Entry>(this, sz, el) {
		    {
			add(new Label(el.label, elf), Coord.of(UI.scale(4), (sz.y - elf.height()) / 2));
		    }

		    public boolean mousedown(MouseDownEvent ev) {
			super.mousedown(ev);
			if(ev.b == 1)
			    choose(el);
			return(true);
		    }
		});
	}
    }

    public OptSearch(OptWnd opts) {
	super(Coord.z, "Search Settings");
	this.opts = opts;
	rls = add(new Results(UI.scale(320, 400)), Coord.z);
	sbox = add(new TextEntry(UI.scale(320), "") {
		protected void changed() {
		    refilter();
		}

		public void activate(String text) {
		    if(rls.sel != null)
			choose(rls.sel);
		}
	    }, 0, rls.sz.y);
	pack();
	setfocus(sbox);
    }

    private void choose(Entry e) {
	opts.show(true);
	opts.raise();
	opts.chpanel(e.panel);
    }

    /* Force every lazily-built OptWnd tab (Video/Audio/Keybindings) to
     * materialize so its settings show up in the index too. */
    private void preloadall() {
	List<OptWnd.PButton> openers = new ArrayList<>();
	for(Widget w : opts.main.children()) {
	    if(w instanceof OptWnd.PButton)
		openers.add((OptWnd.PButton)w);
	}
	for(Widget w : opts.advancedSettings.children()) {
	    if(w instanceof OptWnd.PButton)
		openers.add((OptWnd.PButton)w);
	}
	for(OptWnd.PButton pb : openers)
	    pb.preload();
    }

    private List<Entry> buildindex() {
	preloadall();
	List<Entry> found = new ArrayList<>();
	for(CheckBox cb : opts.children(CheckBox.class)) {
	    if(cb.lbl == null)
		continue;
	    String txt = cb.lbl.text;
	    if((txt == null) || txt.isEmpty())
		continue;
	    OptWnd.Panel p = cb.getparent(OptWnd.Panel.class);
	    if(p == null)
		continue;
	    found.add(new Entry(txt, p));
	}
	for(Label lb : opts.children(Label.class)) {
	    String txt = lb.texts;
	    if((txt == null) || txt.isEmpty())
		continue;
	    OptWnd.Panel p = lb.getparent(OptWnd.Panel.class);
	    if(p == null)
		continue;
	    found.add(new Entry(txt, p));
	}
	return(found);
    }

    private void refilter() {
	String needle = sbox.text().toLowerCase();
	List<Entry> found = new ArrayList<>();
	for(Entry e : all) {
	    if(Fuzzy.fuzzyContains(e.label.toLowerCase(), needle))
		found.add(e);
	}
	found.sort(Comparator.comparingDouble(e -> -Fuzzy.jaccardSimilarity(needle, e.label.toLowerCase())));
	filtered = found;
	rls.display(0);
    }

    public void tick(double dt) {
	if(!built && opts != null) {
	    built = true;
	    all = buildindex();
	    refilter();
	}
	super.tick(dt);
    }
}
