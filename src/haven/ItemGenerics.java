package haven;

import java.util.*;

/**
 * Maps generic category names (as used on the Ring of Brodgar wiki) to
 * the set of item names that belong to each category.
 * Used by inventory search so that e.g. searching "string" highlights
 * Reed Twine, Grass Twine, etc.
 */
public class ItemGenerics {

    // category name (lowercase) -> set of item names (lowercase)
    public static final Map<String, Set<String>> GENERICS;

    static {
        Map<String, Set<String>> m = new LinkedHashMap<>();

        add(m, "any flour",
            "Barley Flour", "Millet Flour", "Wheat Flour");

        add(m, "any mushroom",
            "Bay Bolete", "Black Trumpets", "Bloated Bolete", "Block of Trombone Chantrelle",
            "Button Mushroom", "Cave Lantern", "Chantrelles", "Cremini Mushroom",
            "Dried Morels", "Fairy Mushroom", "Field Blewits", "Giant Puffball",
            "Indigo Cap", "Liberty Caps", "Oyster Mushroom", "Parasol Mushroom",
            "Parboiled Morels", "Portobello Mushroom", "Ruby Bolete", "Snowtop",
            "Stalagoom", "Troll Mushrooms", "Yellowfeet");

        add(m, "any onion",
            "Crying Red Onion", "Crying Yellow Onion", "Garlic", "Leek",
            "Pickled Onions", "Red Onion", "Wild Onion", "Yellow Onion");

        add(m, "any pigment",
            "Beige Pigment", "Black Pigment", "Blue Pigment", "Brown Pigment",
            "Gray Pigment", "Green Pigment", "Lime Pigment", "Orange Pigment",
            "Pink Pigment", "Purple Pigment", "Red Pigment", "Teal Pigment",
            "Turquoise Pigment", "White Pigment", "Yellow Pigment");

        add(m, "any snail",
            "Forest Snail", "Lake Snail");

        add(m, "any stuffing",
            "Meat Stuffing", "Mushroom Stuffing", "Roe Stuffing", "Vegetable Stuffing");

        add(m, "bait",
            "Ant Empress", "Ant Larvae", "Ant Pupae", "Ant Queen", "Ant Soldiers",
            "Aphids", "Bay Shrimp", "Bee Larvae", "Brimstone Butterfly", "Cave Moth",
            "Chum Bait", "Dumbledore", "Earthworm", "Emerald Dragonfly", "Entrails",
            "Firefly", "Grasshopper", "Grub", "Ladybug", "Leech", "Monarch Butterfly",
            "Moonmoth", "Raw Crab", "Raw Lobster", "Ruby Dragonfly", "Sand Flea",
            "Silkmoth", "Silkworm", "Silkworm Egg", "Springtime Bumblebee",
            "Stag Beetle", "Tick", "Upside-Downbeldore", "Waterstrider", "Woodworm");

        add(m, "bar of any metal",
            "Bar of Bronze", "Bar of Cast Iron", "Bar of Copper", "Bar of Gold",
            "Bar of Lead", "Bar of Meteoric Iron", "Bar of Rose Gold", "Bar of Silver",
            "Bar of Steel", "Bar of Tin", "Bar of Wrought Iron");

        add(m, "bar of common metal",
            "Bar of Bronze", "Bar of Cast Iron", "Bar of Copper", "Bar of Lead",
            "Bar of Meteoric Iron", "Bar of Steel", "Bar of Tin", "Bar of Wrought Iron");

        add(m, "bar of hard metal",
            "Bar of Bronze", "Bar of Cast Iron", "Bar of Meteoric Iron",
            "Bar of Steel", "Bar of Wrought Iron");

        add(m, "bar of precious metal",
            "Bar of Gold", "Bar of Rose Gold", "Bar of Silver");

        add(m, "bar of white metal",
            "Bar of Lead", "Bar of Tin");

        add(m, "berry",
            "Blackberry", "Blackcurrant", "Blueberries", "Candleberry", "Cherries",
            "Dog Rose Hips", "Elderberries", "Gooseberry", "Lingonberries", "Mulberry",
            "Raspberry", "Redcurrant", "Seaberries", "Sloan Berries", "Strawberry",
            "Wood Strawberry", "Yesteryear's Cherries", "Yesteryear's Gooseberry",
            "Yesteryear's Mulberry", "Yesteryear's Raspberry", "Yesteryear's Seaberries",
            "Yesteryear's Wood Strawberry");

        add(m, "bone material",
            "Adder Skeleton", "Ant Chitin", "Bear Tooth", "Bee Chitin", "Billygoat Horn",
            "Boar Tusk", "Bog Turtle Shell", "Boreworm Beak", "Cachalot Tooth",
            "Cave Louse Chitin", "Cave Louse Leg", "Crabshell", "Flipper Bones",
            "Ice Bear Tooth", "Lynx Claws", "Mammoth Tusk", "Mole's Pawbone",
            "Moose Antlers", "Mouflon Horn", "Narwhal Tusk", "Orca Tooth",
            "Red Deer Antlers", "Reindeer Antlers", "Roe Deer Antlers", "Troll Skull",
            "Troll Tusks", "Trollbone", "Walrus Tusk", "Whale Bone Material",
            "Wildgoat Horn", "Wishbone", "Wolf's Claw");

        add(m, "bug",
            "Ant Empress", "Ant Larvae", "Ant Pupae", "Ant Queen", "Ant Soldiers",
            "Aphids", "Bee Larvae", "Brimstone Butterfly", "Cave Centipede", "Cave Moth",
            "Dead Wood Scorpion", "Dumbledore", "Emerald Dragonfly", "Firefly",
            "Grasshopper", "Grub", "Itsy Bitsy Spider", "Ladybug", "Monarch Butterfly",
            "Moonmoth", "Ruby Dragonfly", "Sand Flea", "Silkmoth", "Silkworm",
            "Springtime Bumblebee", "Stag Beetle", "The Bee That Stung", "Tick",
            "Upside-Downbeldore", "Waterstrider", "Woodworm");

        add(m, "candle",
            "Tallow Candle", "Wax Candle");

        add(m, "casting material",
            "Bad Sand", "Clay", "Sand");

        add(m, "chitin",
            "Ant Chitin", "Bee Chitin", "Cave Louse Chitin");

        add(m, "clean animal carcass",
            "Clean Adder Carcass", "Clean Hedgehog Carcass", "Clean Mole Carcass",
            "Clean Rabbit Carcass", "Clean Squirrel Carcass", "Clean Stoat Carcass",
            "Cleaned Bat", "Cleaned Bog Turtle", "Cleaned Bullfinch", "Cleaned Chicken",
            "Cleaned Crane", "Cleaned Eagle Owl", "Cleaned Golden Eagle", "Cleaned Goshawk",
            "Cleaned Magpie", "Cleaned Mallard", "Cleaned Pelican", "Cleaned Ptarmigan",
            "Cleaned Quail", "Cleaned Rock Dove", "Cleaned Seagull", "Cleaned Swan",
            "Cleaned Wood Grouse Cock", "Cleaned Wood Grouse Hen");

        add(m, "clean bird carcass",
            "Cleaned Bullfinch", "Cleaned Chicken", "Cleaned Crane", "Cleaned Golden Eagle",
            "Cleaned Magpie", "Cleaned Mallard", "Cleaned Pelican", "Cleaned Ptarmigan",
            "Cleaned Quail", "Cleaned Rock Dove", "Cleaned Seagull", "Cleaned Swan",
            "Cleaned Wood Grouse Cock", "Cleaned Wood Grouse Hen");

        add(m, "cloth",
            "Ermine Cloth", "Felt", "Golden Cloth", "Hemp Cloth", "Leather Fabric",
            "Linen Cloth", "Mohair Cloth", "Primitive Cloth", "Rat Cloth",
            "Silk Cloth", "Wool Cloth");

        add(m, "crop seeds",
            "Malted Wheat", "Seeds of Barley", "Seeds of Carrot", "Seeds of Corn Grass",
            "Seeds of Cucumber", "Seeds of Flax", "Seeds of Grape", "Seeds of Green Kale",
            "Seeds of Hemp", "Seeds of Leek", "Seeds of Lettuce", "Seeds of Millet",
            "Seeds of Pipeweed", "Seeds of Poppy", "Seeds of Pumpkin", "Seeds of Radish",
            "Seeds of Turnip", "Seeds of Watermelon", "Seeds of Wheat",
            "Wild Kale Seeds", "Wildflower Seeds");

        add(m, "decent-sized conifer cone",
            "Black Pine Cone", "Cedar Cone", "Dwarf Pine Cone", "Fir Cone",
            "Larch Cones", "Pine Cone", "Silverfir Cone", "Spruce Cone",
            "Stone Pine Cone", "Unusually Large Hop Cone");

        add(m, "dried fruit",
            "Dried Fig", "Prune", "Raisins");

        add(m, "edible mushroom",
            "Bay Bolete", "Black Truffles", "Bloated Bolete", "Block of Trombone Chantrelle",
            "Blue Truffles", "Button Mushroom", "Chantrelles", "Cremini Mushroom",
            "Field Blewits", "Giant Puffball", "Liberty Caps", "Oyster Mushroom",
            "Parasol Mushroom", "Parboiled Morels", "Portobello Mushroom", "Ruby Bolete",
            "Snowtop", "Stalagoom", "Troll Mushrooms", "White Truffles", "Yellowfeet");

        add(m, "edible seashell",
            "Gooseneck Barnacle", "Lake Snail", "Oyster", "Pearl Oyster",
            "Razor Clam", "River Pearl Mussel", "Round Clam");

        add(m, "egg",
            "Bullfinch Egg", "Chicken Egg", "Magpie Egg", "Rock Dove Egg",
            "Wood Grouse Egg");

        add(m, "feather",
            "Bullfinch Feather", "Chicken Feathers", "Crane Feather", "Eagle Owl Feather",
            "Garefowl Feather", "Golden Eagle Feather", "Goshawk Feather",
            "Magpie Feather", "Mallard Feather", "Pelican Feather", "Ptarmigan Feather",
            "Quail Feather", "Rock Dove Feather", "Seagull Feather", "Swan Feather",
            "Wood Grouse Feather");

        add(m, "filet of any fish",
            "Filet of Abyss Gazer", "Filet of Asp", "Filet of Bass", "Filet of Bream",
            "Filet of Brill", "Filet of Burbot", "Filet of Carp", "Filet of Catfish",
            "Filet of Cave Angler", "Filet of Cave Sculpin", "Filet of Cavelacanth",
            "Filet of Chub", "Filet of Cod", "Filet of Eel", "Filet of Grayling",
            "Filet of Haddock", "Filet of Herring", "Filet of Ide", "Filet of Lavaret",
            "Filet of Mackerel", "Filet of Mullet", "Filet of Pale Ghostfish",
            "Filet of Perch", "Filet of Pike", "Filet of Plaice", "Filet of Pomfret",
            "Filet of Roach", "Filet of Rose Fish", "Filet of Ruffe", "Filet of Saithe",
            "Filet of Salmon", "Filet of Silver Bream", "Filet of Smelt",
            "Filet of Sturgeon", "Filet of Tench", "Filet of Trout", "Filet of Whiting",
            "Filet of Zander", "Filet of Zope");

        add(m, "fine clay",
            "Pit Clay", "Soap Clay");

        add(m, "fine feather",
            "Eagle Owl Feather", "Garefowl Feather", "Golden Eagle Feather",
            "Goshawk Feather", "Mallard Feather", "Quail Feather", "Swan Feather",
            "Wood Grouse Feather");

        add(m, "finebone",
            "Bear Tooth", "Billygoat Horn", "Boar Tusk", "Bog Turtle Shell",
            "Boreworm Beak", "Cachalot Tooth", "Flipper Bones", "Ice Bear Tooth",
            "Lynx Claws", "Mole's Pawbone", "Mouflon Horn", "Narwhal Tusk",
            "Orca Tooth", "Red Deer Antlers", "Reindeer Antlers", "Roe Deer Antlers",
            "Wildgoat Horn", "Wolf's Claw");

        add(m, "finer plant fibre",
            "Flax Fibre", "Hemp Fibre");

        add(m, "fishline",
            "Bushcraft Fishline", "Farmer's Fishline", "Fine Fishline",
            "Macabre Fishline", "Shepherd's Fishline", "Shoreline Fishline",
            "Tanner's Fishline", "Woodsman's Fishline");

        add(m, "flower",
            "Black Henbane", "Blood Stern", "Camomile", "Cavebulb", "Chiming Bluebell",
            "Clover", "Coltsfoot", "Crocus", "Dandelion", "Edelweiß", "Frog's Crown",
            "Frost Flower", "Heartsease", "Lupine", "Marsh-Mallow", "Poppy Flower",
            "Stinging Nettle", "Tansy", "Thorny Thistle", "Uncommon Snapdragon",
            "Wintergreen", "Yarrow");

        add(m, "fruit",
            "Arrowwood Berries", "Bittersweet Nightshade Berries", "Blackberry",
            "Blackcurrant", "Caprifole Berries", "Cherries", "Dog Rose Hips",
            "Elderberries", "Fig", "Gooseberry", "Gorse", "Grapes", "Green Apple",
            "Hollyberries", "Lemon", "Medlar", "Mulberry", "Orange", "Pear",
            "Persimmon", "Plum", "Quince", "Raspberry", "Red Apple", "Redcurrant",
            "Seaberries", "Sloan Berries", "Sorb Apple", "Tibast Berries",
            "Tundra Rose Fruit", "Watermelon Slice", "Wood Strawberry",
            "Yesteryear's Carob Pod", "Yesteryear's Cherries", "Yesteryear's Crabapple",
            "Yesteryear's Elderberries", "Yesteryear's Fig", "Yesteryear's Gooseberry",
            "Yesteryear's Lemon", "Yesteryear's Medlar", "Yesteryear's Mulberry",
            "Yesteryear's Orange", "Yesteryear's Pear", "Yesteryear's Persimmon",
            "Yesteryear's Plum", "Yesteryear's Quince", "Yesteryear's Raspberry",
            "Yesteryear's Red Apple", "Yesteryear's Redcurrant", "Yesteryear's Seaberries",
            "Yesteryear's Sorb Apple", "Yesteryear's Wood Strawberry");

        add(m, "frutti di mare",
            "Bay Shrimp", "Gooseneck Barnacle", "Lake Snail", "Oyster", "Pearl Oyster",
            "Raw Crab", "Raw Lobster", "Razor Clam", "River Pearl Mussel", "Round Clam");

        add(m, "gellant",
            "Cave Slime", "Gelatin");

        add(m, "giant ant",
            "Ant Larvae", "Ant Pupae", "Ant Soldiers", "Aphids");

        add(m, "glass",
            "Molten Glass", "Raw Glass");

        add(m, "goat horn",
            "Billygoat Horn", "Wildgoat Horn");

        add(m, "honey",
            "Domestic Honey", "Wild-bee Honey");

        add(m, "leaf",
            "Beetroot Leaves", "Black Tea Leaves", "Conker Leaf", "Dusk Fern",
            "Fig Leaf", "Fresh Tea Leaves", "Green Kale", "Green Kelp",
            "Green Tea Leaves", "Heartwood Leaves", "Laurel Leaf", "Lettuce Leaf",
            "Maple Leaf", "Mulberry Leaf", "Perfect Autumn Leaf",
            "Swamplily Leaf Shred", "Wildkale Leaf");

        add(m, "milk",
            "Aurochs' Milk", "Cow's Milk", "Goat's Milk", "Milk", "Sheep's Milk");

        add(m, "nugget of any metal",
            "Bronze Nugget", "Cast Iron Nugget", "Copper Nugget", "Gold Egg",
            "Gold Nugget", "Lead Nugget", "Meteoric Iron Nugget", "Rose Gold Nugget",
            "Silver Nugget", "Steel Nugget", "Tin Nugget", "Wrought Iron Nugget");

        add(m, "nugget of common metal",
            "Bronze Nugget", "Cast Iron Nugget", "Copper Nugget", "Lead Nugget",
            "Meteoric Iron Nugget", "Steel Nugget", "Tin Nugget", "Wrought Iron Nugget");

        add(m, "nugget of hard metal",
            "Bronze Nugget", "Cast Iron Nugget", "Meteoric Iron Nugget",
            "Steel Nugget", "Wrought Iron Nugget");

        add(m, "nugget of precious metal",
            "Gold Egg", "Gold Nugget", "Rose Gold Nugget", "Silver Nugget");

        add(m, "nugget of white metal",
            "Lead Nugget", "Tin Nugget");

        add(m, "nuts",
            "Almond", "Beech Nuts", "Carob Pod", "Chestnut", "Hazelnut",
            "King's Acorn", "Oak Acorn", "Walnut", "Withercorn");

        add(m, "ore",
            "Black Ore", "Bloodstone", "Cassiterite", "Chalcopyrite", "Cinnabar",
            "Direvein", "Galena", "Heavy Earth", "Horn Silver", "Iron Ochre",
            "Lead Glance", "Leaf Ore", "Malachite", "Meteorite", "Peacock Ore",
            "Schrifterz", "Silvershine", "Wine Glance");

        add(m, "pearl",
            "Oyster Pearl", "Pink Pearl", "River Pearl");

        add(m, "poultry",
            "Bullfinch Meat", "Chicken Meat", "Crane Meat", "Eagle Owl Meat",
            "Golden Eagle Meat", "Goshawk Meat", "Magpie Meat", "Mallard Meat",
            "Pelican Meat", "Ptarmigan Meat", "Quail Meat", "Raw Garefowl",
            "Rock Dove Meat", "Seagull Meat", "Swan Meat", "Wood Grouse Meat");

        add(m, "prepared animal hide",
            "Adder Hide", "Aurochs Hide", "Badger Hide", "Bat Hide", "Bear Hide",
            "Beaver Hide", "Boar hide", "Boreworm Hide", "Cattle Hide",
            "Cave Angler Scales", "Caverat Hide", "Ermine", "Fox Hide", "Goat Hide",
            "Grey Seal Hide", "Hedgehog Skin", "Horse Hide", "Ice Bear Hide",
            "Lynx Hide", "Mammoth Hide", "Mole Hide", "Moose Hide", "Mouflon Hide",
            "Narwhal Hide", "Otter Hide", "Pigskin", "Rabbit Fur", "Red Deer Hide",
            "Reindeer Hide", "Roe Deer Hide", "Sheepskin", "Squirrel Hide",
            "Squirrel Tail", "Stoat Hide", "Tame Reindeer Hide", "Troll Hide",
            "Walrus Hide", "Wildgoat Hide", "Wildhorse Hide", "Wolf Hide",
            "Wolverine Hide");

        add(m, "raw meat",
            "Ant Meat", "Bee Meat", "Bollock", "Boreworm Meat", "Bullfinch Meat",
            "Cave Louse Meat", "Chasm Conch Meat", "Chicken Meat", "Crane Meat",
            "Eagle Owl Meat", "Golden Eagle Meat", "Goshawk Meat", "Jotun Clam Meat",
            "Magpie Meat", "Mallard Meat", "Mammoth Meat", "Pelican Meat",
            "Ptarmigan Meat", "Quail Meat", "Raw Adder", "Raw Badger", "Raw Bat",
            "Raw Bear", "Raw Beaver", "Raw Beef", "Raw Bog Turtle", "Raw Cachalot",
            "Raw Caverat", "Raw Chevon", "Raw Fox", "Raw Garefowl", "Raw Grey Seal",
            "Raw Hedgehog", "Raw Horse", "Raw Ice Bear", "Raw Lynx", "Raw Mole",
            "Raw Moose", "Raw Mutton", "Raw Narwhal", "Raw Orca", "Raw Otter",
            "Raw Pork", "Raw Rabbit", "Raw Reindeer Venison", "Raw Roe Venison",
            "Raw Squirrel", "Raw Stoat", "Raw Tame Reindeer", "Raw Venison",
            "Raw Walrus", "Raw Wild Beef", "Raw Wild Mutton", "Raw Wild Pork",
            "Raw Wildgoat", "Raw Wolf", "Raw Wolverine", "Rock Dove Meat",
            "Seagull Meat", "Swan Meat", "Troll Meat", "Wood Grouse Meat");

        add(m, "royal ant",
            "Ant Empress", "Ant Queen");

        add(m, "salad greens",
            "Beetroot Leaves", "Brown Kelp", "Driftkelp", "Dusk Fern", "Green Kale",
            "Green Kelp", "Heartwood Leaves", "Lettuce Leaf", "Marsh-Mallow",
            "Stinging Nettle", "Wildkale Leaf");

        add(m, "seed of tree or bush",
            "Acacia Pod", "Alder Catkin", "Almond", "Arrowwood Berries", "Ash Samaras",
            "Aspen Catkin", "Bay Willow Catkins", "Beech Nuts", "Birch Catkin",
            "Birdcherries", "Bittersweet Nightshade Berries", "Black Pine Cone",
            "Black Poplar Catkin", "Blackberry", "Blackcurrant", "Bog-Myrtle Cones",
            "Boxwood Seeds", "Buckthorn Drupes", "Caprifole Berries", "Carob Pod",
            "Cedar Cone", "Checker Tree Fruits", "Cherries", "Cherry Kernels",
            "Chestnut", "Conker", "Cork", "Crabapple", "Crampbark Berries",
            "Cypress Cone", "Dog Rose Hips", "Dogwood Seeds", "Dragon Tree Seeds",
            "Dwarf Pine Cone", "Elderberries", "Elm Seedling", "Fig", "Fir Cone",
            "Fly Woodbine Berries", "Gloomcap Spores", "Gnome's Cap Spore",
            "Goldenchain Seeds", "Gooseberry", "Gorse", "Gray Alder Cones",
            "Green Apple Core", "Hawthorn Fruits", "Hazelnut", "Hoarwithy Berries",
            "Hollyberries", "Hornbeam Catkin", "Juniper Berries", "King's Acorn",
            "Larch Cones", "Laurel Seeds", "Lemon Seed", "Linden Fruits",
            "Lote Tree Drupes", "Maple Samara", "Mastic Fruit", "Mayflower Pomes",
            "Mound Beans", "Mulberry", "Oak Acorn", "Olive", "Olive Kernel",
            "Orange Seed", "Osier Catkin", "Pear Core", "Pine Cone", "Plane Seedpods",
            "Plum Kernel", "Poplar Catkin", "Quince Core", "Raspberry", "Red Apple Core",
            "Redcurrant", "Rowan Berries", "Sallow Catkin", "Seaberries",
            "Silverfir Cone", "Sloan Berries", "Sorb Apple Core", "Spindleberries",
            "Spruce Cone", "Stone Pine Cone", "Sweetgum Seedpod", "Sycamore Seed",
            "Tamarisk Seeds", "Teabush Seedpod", "Tibast Berries", "Towercap Spore",
            "Tree Heath Seed", "Trombone Chantrelle Spore", "Tundra Rose Fruit",
            "Walnut", "Warty Birch Catkin", "Whitebeam Fruit", "Willow Catkin",
            "Withercorn", "Wych Elm Samara", "Yesteryear's Cherries",
            "Yesteryear's Crabapple", "Yesteryear's Fig", "Yesteryear's Gooseberry",
            "Yesteryear's Mulberry", "Yesteryear's Raspberry", "Yesteryear's Seaberries",
            "Yew Cones", "Zelkova Catkin");

        add(m, "sharp tool",
            "Bronze Sword", "Butcher's Cleaver", "Ceramic Knife", "Flint Knife",
            "Fyrdsman's Sword", "Hirdsman's Sword", "Metal Axe", "Obsidian Dagger",
            "Stone Axe", "Tinker's Throwing Axe", "Woodsman's Axe");

        add(m, "solid fat",
            "Butter", "Hvalraf", "Rendered Animal Fat");

        add(m, "spices",
            "Ambergris", "Black Pepper", "Chives", "Clove of Garlic", "Dill",
            "Juniper Berries", "Kvann", "Laurel Leaf", "Propolis", "Sage",
            "Salt", "Tansy", "Thyme");

        add(m, "stone",
            "Alabaster", "Apatite", "Arkose", "Basalt", "Bat Rock", "Black Coal",
            "Black Ore", "Bloodstone", "Breccia", "Cassiterite", "Cat Gold",
            "Chalcopyrite", "Chert", "Cinnabar", "Diabase", "Diorite", "Direvein",
            "Dolomite", "Dross", "Eclogite", "Feldspar", "Flint", "Fluorospar",
            "Gabbro", "Galena", "Gneiss", "Granite", "Graywacke", "Greenschist",
            "Heavy Earth", "Horn Silver", "Hornblende", "Iron Ochre", "Jasper",
            "Korund", "Kyanite", "Lava Rock", "Lead Glance", "Leaf Ore", "Limestone",
            "Malachite", "Marble", "Meteorite", "Mica", "Microlite", "Obsidian",
            "Olivine", "Orthoclase", "Peacock Ore", "Pegmatite", "Porphyry",
            "Pumice", "Quarryartz", "Quartz", "Rhyolite", "Rock Crystal", "Rock Salt",
            "Sandstone", "Schist", "Schrifterz", "Serpentine", "Shard of Conch",
            "Silvershine", "Slag", "Slate", "Soapstone", "Sodalite", "Sunstone",
            "Wine Glance", "Zincspar");

        add(m, "string",
            "Bark Cordage", "Cattail Fibres", "Finer Plant Fibre", "Flax Fibre",
            "Grass Twine", "Hemp Fibre", "Hide Strap", "Mohair Yarn", "Rat Fibre",
            "Reed Twine", "Spindly Taproot", "Stinging Nettle", "Straw Twine",
            "Toadflax", "Tough Root", "Troll Hair", "Wildfibre", "Yarn");

        add(m, "sweetener",
            "Birchsap", "Domestic Honey", "Maplesap", "Nectar", "Wild-bee Honey");

        add(m, "table",
            "Cottage Table", "Elegant Table", "Rustic Table", "Stone Table");

        add(m, "thatching material",
            "Alder Bough", "Beech Bough", "Brown Kelp", "Cured Pipeweed", "Elm Bough",
            "Fir Bough", "Fresh Leaf of Pipeweed", "Glimmermoss", "Gray Alder Bough",
            "Linden Bough", "Moundwood Bough", "Poplar Bough", "Reeds",
            "Spruce Bough", "Standing Grass", "Straw", "Sweetgum Bough",
            "Tarsticks", "Yew Bough");

        add(m, "toolbelt",
            "Exquisite Belt", "Grand Belt", "Hunter's Belt", "Poor Man's Belt",
            "Reedweave Belt", "Rope Belt", "Snakeskin Belt", "Troll Belt");

        add(m, "tree bough",
            "Alder Bough", "Beech Bough", "Elm Bough", "Fir Bough", "Gray Alder Bough",
            "Linden Bough", "Moundwood Bough", "Poplar Bough", "Spruce Bough",
            "Sweetgum Bough", "Yew Bough");

        add(m, "tuber",
            "Beetroot", "Carrot", "Cattail Roots", "Cavebulb", "Odd Tuber",
            "Radish", "Turnip", "Weird Beetroot", "Wild Tuber");

        add(m, "vegetable oil",
            "Hempseed Oil", "Linseed Oil", "Olive Oil");

        add(m, "wax",
            "Beeswax", "Candleberry Wax", "Hvalraf");

        add(m, "weavable grass",
            "Reeds", "Standing Grass", "Straw");

        add(m, "weird meat",
            "Ant Meat", "Bee Meat", "Boreworm Meat", "Cave Louse Meat",
            "Chasm Conch Meat", "Troll Meat");

        add(m, "wicker",
            "Bark Cordage", "Branch", "Grass Twine", "Olive Branch",
            "Straw Twine", "Tough Root");

        // Extra SMW-tracked generics
        add(m, "brain",
            "Big Brain", "Brain", "Small Brain", "Tiny Brain");

        add(m, "clay",
            "Acre Clay", "Ball Clay", "Bone Clay", "Cave Clay", "Coade Clay",
            "Gray Clay", "Pit Clay", "Potter's Clay", "Riverbed Clay",
            "Sea Clay", "Soap Clay");

        add(m, "intestines",
            "Jelly Casing", "Stitched Casing");

        add(m, "wool",
            "Mohair");

        // ── Fish ────────────────────────────────────────────────────────────────
        // Raw fish species + all preparations.  "filet of any fish" is a known
        // category so expand() will pull in all 39 filets automatically.
        add(m, "fish",
            // raw species
            "Abyss Gazer", "Asp", "Bass", "Bream", "Brill", "Burbot", "Carp",
            "Catfish", "Cave Angler", "Cave Sculpin", "Cavelacanth", "Chub",
            "Cod", "Eel", "Grayling", "Haddock", "Herring", "Ide", "Lavaret",
            "Mackerel", "Mullet", "Pale Ghostfish", "Perch", "Pike", "Plaice",
            "Pomfret", "Roach", "Rose Fish", "Ruffe", "Saithe", "Salmon",
            "Seahorse", "Silver Bream", "Smelt", "Sturgeon", "Tench", "Trout",
            "Whiting", "Zander", "Zope",
            // sub-category reference — expand() turns this into all 39 filets
            "filet of any fish",
            // dried filets
            "Dried Filet of Abyss Gazer", "Dried Filet of Asp", "Dried Filet of Bass",
            "Dried Filet of Bream", "Dried Filet of Brill", "Dried Filet of Burbot",
            "Dried Filet of Carp", "Dried Filet of Catfish", "Dried Filet of Cave Angler",
            "Dried Filet of Cave Sculpin", "Dried Filet of Cavelacanth", "Dried Filet of Chub",
            "Dried Filet of Cod", "Dried Filet of Eel", "Dried Filet of Grayling",
            "Dried Filet of Haddock", "Dried Filet of Herring", "Dried Filet of Ide",
            "Dried Filet of Lavaret", "Dried Filet of Mackerel", "Dried Filet of Mullet",
            "Dried Filet of Pale Ghostfish", "Dried Filet of Perch", "Dried Filet of Pike",
            "Dried Filet of Plaice", "Dried Filet of Pomfret", "Dried Filet of Roach",
            "Dried Filet of Rose Fish", "Dried Filet of Ruffe", "Dried Filet of Saithe",
            "Dried Filet of Salmon", "Dried Filet of Silver Bream", "Dried Filet of Smelt",
            "Dried Filet of Sturgeon", "Dried Filet of Tench", "Dried Filet of Trout",
            "Dried Filet of Whiting", "Dried Filet of Zander", "Dried Filet of Zope",
            // roasted filets
            "Roast Filet of Abyss Gazer", "Roast Filet of Asp", "Roast Filet of Bass",
            "Roast Filet of Bream", "Roast Filet of Brill", "Roast Filet of Burbot",
            "Roast Filet of Carp", "Roast Filet of Catfish", "Roast Filet of Cave Angler",
            "Roast Filet of Cave Sculpin", "Roast Filet of Cavelacanth", "Roast Filet of Chub",
            "Roast Filet of Cod", "Roast Filet of Eel", "Roast Filet of Grayling",
            "Roast Filet of Haddock", "Roast Filet of Herring", "Roast Filet of Ide",
            "Roast Filet of Lavaret", "Roast Filet of Mackerel", "Roast Filet of Mullet",
            "Roast Filet of Pale Ghostfish", "Roast Filet of Perch", "Roast Filet of Pike",
            "Roast Filet of Plaice", "Roast Filet of Pomfret", "Roast Filet of Roach",
            "Roast Filet of Rose Fish", "Roast Filet of Ruffe", "Roast Filet of Saithe",
            "Roast Filet of Salmon", "Roast Filet of Silver Bream", "Roast Filet of Smelt",
            "Roast Filet of Sturgeon", "Roast Filet of Tench", "Roast Filet of Trout",
            "Roast Filet of Whiting", "Roast Filet of Zander", "Roast Filet of Zope",
            // spitroasted fish
            "Spitroast Asp", "Spitroast Bass", "Spitroast Bream", "Spitroast Brill",
            "Spitroast Burbot", "Spitroast Carp", "Spitroast Catfish",
            "Spitroast Cave Angler", "Spitroast Cave Sculpin", "Spitroast Cavelacanth",
            "Spitroast Chub", "Spitroast Cod", "Spitroast Eel", "Spitroast Grayling",
            "Spitroast Haddock", "Spitroast Herring", "Spitroast Ide",
            "Spitroast Lavaret", "Spitroast Mackerel", "Spitroast Mullet",
            "Spitroast Pale Ghostfish", "Spitroast Perch", "Spitroast Pike",
            "Spitroast Plaice", "Spitroast Pomfret", "Spitroast Roach",
            "Spitroast Rose Fish", "Spitroast Ruffe", "Spitroast Saithe",
            "Spitroast Salmon", "Spitroast Silver Bream", "Spitroast Smelt",
            "Spitroast Sturgeon", "Spitroast Tench", "Spitroast Trout",
            "Spitroast Whiting", "Spitroast Zander", "Spitroast Zope",
            // other fish dishes
            "Baked Birchbark Bream", "Birchbark Bream", "Boiled River Pearl Mussel",
            "Broiled Burbot", "Butter-Chived Trout", "Caviar Canapé", "Crab Cakes",
            "Crab Roe", "Fineroe", "Fish in Tears", "Fishballs", "Fishpie",
            "Fishsticks", "Fishwrap", "Fishy Eyeball", "Iced Caviar", "Lemon Fish",
            "Pan-Seared Fish", "Perched Perch", "Roeboat", "Roast Roach Wrap",
            "Wellplaiced Pie", "Zesty Brill");

        // ── Ingredients ──────────────────────────────────────────────────────────
        // Raw cooking ingredients — things used to make food but need processing.
        add(m, "ingredients",
            // raw uncooked animal flesh
            "raw meat", "poultry", "weird meat",
            // core cooking ingredients
            "any onion", "any flour", "tuber", "egg", "milk",
            "spices", "any stuffing",
            // cooking fats and oils
            "solid fat", "vegetable oil",
            // raw fish filets (uncooked, need cooking)
            "filet of any fish",
            // whole fish (need filleting/cooking before eating)
            "Abyss Gazer", "Asp", "Bass", "Bream", "Brill", "Burbot", "Carp",
            "Catfish", "Cave Angler", "Cave Sculpin", "Cavelacanth", "Chub",
            "Cod", "Eel", "Grayling", "Haddock", "Herring", "Ide", "Lavaret",
            "Mackerel", "Mullet", "Pale Ghostfish", "Perch", "Pike", "Plaice",
            "Pomfret", "Roach", "Rose Fish", "Ruffe", "Saithe", "Salmon",
            "Silver Bream", "Smelt", "Sturgeon", "Tench", "Trout",
            "Whiting", "Zander", "Zope");

        // ── Food ─────────────────────────────────────────────────────────────────
        // Everything in the wiki's Category:Foods — directly edible in-game.
        add(m, "food",
            // sub-category refs that are fully contained in Category:Foods
            "berry", "dried fruit", "edible mushroom",
            // mushrooms in Category:Foods not covered by edible mushroom
            "Black Trumpets", "Dried Morels", "Indigo Cap",
            // edible nuts (King's Acorn / Oak Acorn are for planting, not food)
            "Almond", "Beech Nuts", "Carob Pod", "Chestnut", "Hazelnut", "Walnut", "Withercorn",
            // edible fruits (excluding poisonous/inedible ones in the fruit generic)
            "Fig", "Grapes", "Green Apple", "Lemon", "Medlar", "Orange", "Pear",
            "Persimmon", "Plum", "Quince", "Red Apple", "Sorb Apple", "Watermelon Slice",
            // raw edibles: vegetables, greens, bugs, misc
            "Ant Empress", "Ant Larvae", "Ant Pupae", "Ant Queen", "Ant Soldiers",
            "Aphids", "Bee Larvae", "Beetroot", "Beetroot Leaves", "Bone Marrow",
            "Brown Kelp", "Camomile", "Carrot", "Cattail Roots", "Cave Louse Leg",
            "Cave Slime", "Cavebulb", "Chives", "Cucumber", "Dusk Fern",
            "Grasshopper", "Green Kale", "Green Kelp", "Grub",
            "Head of Lettuce", "Kvann", "Lettuce Leaf", "Marsh-Mallow",
            "Olive", "Peapod", "Pumpkin Flesh", "Raw Beef", "Royal Jelly",
            "Spindly Taproot", "Turnip", "Weird Beetroot", "Wildkale Leaf",
            // boiled/opened seafood
            "Boiled Gooseneck Barnacle", "Boiled Lobster", "Boiled Odds",
            "Boiled Razor Clam", "Boiled River Pearl Mussel", "Boiled Round Clam",
            "Boiled Shrimp", "Opened Oyster", "Opened Pearl Oyster",
            // yesteryear's fruits
            "Yesteryear's Carob Pod", "Yesteryear's Cherries", "Yesteryear's Elderberries",
            "Yesteryear's Fig", "Yesteryear's Lemon", "Yesteryear's Medlar",
            "Yesteryear's Mulberry", "Yesteryear's Olive", "Yesteryear's Orange",
            "Yesteryear's Pear", "Yesteryear's Persimmon", "Yesteryear's Plum",
            "Yesteryear's Quince", "Yesteryear's Raspberry", "Yesteryear's Red Apple",
            "Yesteryear's Redcurrant", "Yesteryear's Sorb Apple",
            // cheeses and curds
            "Abbaye", "Banon", "Brique", "Brodgar Blue Cheese", "Bucheron",
            "Cabrales", "Caciotta", "Cave Cheddar", "Cellar Cheddar", "Chabichou",
            "Chabis", "Cow's Curd", "Creamy Camembert", "Feta", "Formaela",
            "Garrotxa", "Gbejna", "Generic Gouda", "Gevrik", "Goat's Curd",
            "Graviera", "Halloumi", "Harmesan Cheese", "Jorbonzola", "Kasseri",
            "Majorero", "Manchego", "Midnight Blue Cheese", "Mothzarella",
            "Musky Milben", "Oscypki", "Pecorino", "Picodon", "Robiola",
            "Roncal", "Sacrebleu", "Sheep's Curd", "Sunlit Stilton",
            "Tasty Emmentaler", "Zamorano",
            // breads, cakes, pies, pastries
            "Apple Pie", "Bark Bread", "Birthday Cake", "Blueberry Pie",
            "Bread", "Bush Rolls", "Butter Scones", "Carrot Cake", "Cheesecake",
            "Cone Gruel", "Crêpe Citrouille", "Crêpe Noisette", "Dream Cookies",
            "Egg Cake", "Fruit Pie", "Gingerbread Heart", "Gingerbread Man",
            "Gingerbread Woman", "Greenleaf Pie", "Grub Pie", "Honeybun",
            "Jelly Cake", "Lardy Cake", "Lingon Loaf", "Linseed Loaf",
            "Magpie (Pie)", "Marrow Cake", "Meatpie", "Mushroom Pie",
            "Olive Bread", "Onion Bread", "Pancake", "Pea Pie",
            "Plum Pudding", "Pommace Perdue", "Poultry Pot Pie",
            "Pumpkin Bread", "Pumpkin Pie", "Raisin Butter-Cake",
            "Ring of Brodgar (Baking)", "Seedcrisp Flatbread", "Shepherd's Pie",
            "Strawberry Cake", "Twist Bread", "Wellplaiced Pie",
            // sausages, salamis, cold cuts, dogs
            "Badger Botillo", "Bear Salami", "Beaver Dog", "Big Bear Banger",
            "Boar Baloney", "Boar Boudin", "Bulldog", "Chicken Chorizo",
            "Cold Cut", "Cow Chorizo", "Delicious Deer Dog", "Elk Dog",
            "Fox Fuet", "Fox Wurst", "Glazed Grazer Dog", "Hedgedog",
            "Lamb Sausages", "Lynxalami", "Moodog", "Nutjerky", "Piglet Wursts",
            "Running Rabbit Sausage", "Salt Roulade", "Seal Burger",
            "Tame Game Liverwurst", "Wolfdog", "Wonderful Wilderness Wurst",
            // stews, soups, porridges, salads, misc cooked dishes
            "Autumn Steak", "Beaver Delights", "Beeted Bird Breast", "Black Ribeye Steak",
            "Blubber Feast", "Boiled Egg", "Boiled Odds", "Bone Marrow",
            "Bushmeat Strips", "Butcher's Surprise", "Butter Porridge",
            "Butter-steamed Cavebulb", "Buttered Leeks", "Candy Apple", "Candy Cane",
            "Cattail Stew", "Cave Skewer", "Cavedog", "Caviar Canapé", "Centibab",
            "Chewy Chevon", "Chicken Salad", "Clambake", "Cornucopia",
            "Crab Cakes", "Crab Roe", "Crackling Cutlets", "Creamy Cock",
            "Cucumber Salsa", "Curd'n'Chives", "Deep Fried Bird",
            "Dressed Lettuce", "Dried Batwings", "Egg & Bacon",
            "Encumbered Roast", "Escargots d'Amour", "Falltime Beebread",
            "Fat-Braised Veg", "Fineroe", "Fish in Tears", "Fishballs",
            "Fishpie", "Fishsticks", "Fishwrap", "Fishy Eyeball",
            "Fried Egg", "Fruit Jelly", "Fruit Salad", "Fruit Sorbet", "Fruitroast",
            "Glazed Honeyons", "Grilled Frog Legs", "Grub-Grub",
            "Haggis", "Honey Gruel", "Honey'd Bear", "Hop Jellies", "Hot Wings",
            "Iced Caviar", "Jotun's Morsel", "Kebab Meat", "King of the Woods",
            "Kvann", "Lamb & Lynx", "Laurel-Crowned Roast", "Leeky Fowl",
            "Leg of a Boar", "Lemon Fish", "Liver & Onions", "Lizard on Scales",
            "Marrow Roast", "Meat-in-Jelly", "Molehill", "Mothzarella",
            "Moules Frites", "Mushroom & Onion Pirozhki", "Mushroom Mash",
            "Mushroom Spit", "Mushroom-Burst Glutton", "Mushrooms in Jelly",
            "Odds & Ends", "Omelette", "Onion Rings", "Onion Salad",
            "Onion Skewer", "Onioned Escargot", "Packed Pouch", "Pan-Seared Fish",
            "Perched Perch", "Pickled Beetroot", "Pickled Brain", "Pickled Carrot",
            "Pickled Cucumber", "Pickled Egg", "Pickled Herring", "Pickled Olives",
            "Pickled Onions", "Pickled Peas", "Poached Wolverine", "Poppy Pod",
            "Pumpkin Stew", "Rabbit Food", "Rat-on-a-Stick", "Red-Shred Salad",
            "Ring of Brodgar (Seafood)", "Roeboat", "Roasthopper", "Royal Jelly",
            "Shrimp Skewer", "Soot Egg", "Sour Grapes", "Spicy Salad",
            "Spring Stew", "Springtime Beebread", "Steak & Tubers",
            "Stinging Salad", "Strawberries in Cream", "Stuffed Bird",
            "Stuffed Puff", "Summertime Beebread", "Surf'n'Turf", "Swan Neck",
            "Sweet Beets", "Troll Ear", "Troll Nose", "Troll Tail",
            "Troll's Third Eye", "Tuber Mash", "Turnip Fries", "Two-Bird Skewer",
            "Walrus & Carpenter", "Wintertime Beebread",
            // butter/chive dishes
            "Butter-Chived Trout", "Baked Birchbark Bream", "Birchbark Bream",
            "Broiled Burbot",
            // dried filets
            "Dried Filet of Abyss Gazer", "Dried Filet of Asp", "Dried Filet of Bass",
            "Dried Filet of Bream", "Dried Filet of Brill", "Dried Filet of Burbot",
            "Dried Filet of Carp", "Dried Filet of Catfish", "Dried Filet of Cave Angler",
            "Dried Filet of Cave Sculpin", "Dried Filet of Cavelacanth", "Dried Filet of Chub",
            "Dried Filet of Cod", "Dried Filet of Eel", "Dried Filet of Grayling",
            "Dried Filet of Haddock", "Dried Filet of Herring", "Dried Filet of Ide",
            "Dried Filet of Lavaret", "Dried Filet of Mackerel", "Dried Filet of Mullet",
            "Dried Filet of Pale Ghostfish", "Dried Filet of Perch", "Dried Filet of Pike",
            "Dried Filet of Plaice", "Dried Filet of Pomfret", "Dried Filet of Roach",
            "Dried Filet of Rose Fish", "Dried Filet of Ruffe", "Dried Filet of Saithe",
            "Dried Filet of Salmon", "Dried Filet of Silver Bream", "Dried Filet of Smelt",
            "Dried Filet of Sturgeon", "Dried Filet of Tench", "Dried Filet of Trout",
            "Dried Filet of Whiting", "Dried Filet of Zander", "Dried Filet of Zope",
            // roast filets
            "Roast Filet of Abyss Gazer", "Roast Filet of Asp", "Roast Filet of Bass",
            "Roast Filet of Bream", "Roast Filet of Brill", "Roast Filet of Burbot",
            "Roast Filet of Carp", "Roast Filet of Catfish", "Roast Filet of Cave Angler",
            "Roast Filet of Cave Sculpin", "Roast Filet of Cavelacanth", "Roast Filet of Chub",
            "Roast Filet of Cod", "Roast Filet of Eel", "Roast Filet of Grayling",
            "Roast Filet of Haddock", "Roast Filet of Herring", "Roast Filet of Ide",
            "Roast Filet of Lavaret", "Roast Filet of Mackerel", "Roast Filet of Mullet",
            "Roast Filet of Pale Ghostfish", "Roast Filet of Perch", "Roast Filet of Pike",
            "Roast Filet of Plaice", "Roast Filet of Pomfret", "Roast Filet of Roach",
            "Roast Filet of Rose Fish", "Roast Filet of Ruffe", "Roast Filet of Saithe",
            "Roast Filet of Salmon", "Roast Filet of Silver Bream", "Roast Filet of Smelt",
            "Roast Filet of Sturgeon", "Roast Filet of Tench", "Roast Filet of Trout",
            "Roast Filet of Whiting", "Roast Filet of Zander", "Roast Filet of Zope",
            // roasts
            "Roast Adder", "Roast Ant", "Roast Badger", "Roast Bat", "Roast Bear",
            "Roast Beaver", "Roast Bee", "Roast Beef", "Roast Bog Turtle",
            "Roast Boreworm", "Roast Bullfinch", "Roast Cachalot", "Roast Cave Louse",
            "Roast Caverat", "Roast Chasm Conch", "Roast Chestnut", "Roast Chevon",
            "Roast Chicken", "Roast Crab", "Roast Crane", "Roast Eagle Owl",
            "Roast Fox", "Roast Garefowl", "Roast Golden Eagle", "Roast Goshawk",
            "Roast Grey Seal", "Roast Hedgehog", "Roast Horse", "Roast Ice Bear",
            "Roast Jotun Clam", "Roast Lobster", "Roast Lynx", "Roast Magpie",
            "Roast Mallard", "Roast Mammoth", "Roast Meat", "Roast Mole",
            "Roast Moose", "Roast Mutton", "Roast Narwhal", "Roast Orca",
            "Roast Otter", "Roast Pelican", "Roast Pork", "Roast Ptarmigan",
            "Roast Quail", "Roast Rabbit", "Roast Reindeer Venison", "Roast Roach Wrap",
            "Roast Rock Dove", "Roast Roe Venison", "Roast Seagull",
            "Roast Squirrel", "Roast Stoat", "Roast Swan", "Roast Tame Reindeer",
            "Roast Troll", "Roast Venison", "Roast Walrus", "Roast Wild Beef",
            "Roast Wild Mutton", "Roast Wild Pork", "Roast Wildgoat",
            "Roast Wildhorse", "Roast Wolf", "Roast Wolverine", "Roast Wood Grouse",
            // spitroasts
            "Spitroast Abyss Gazer", "Spitroast Adder", "Spitroast Asp",
            "Spitroast Badger", "Spitroast Bass", "Spitroast Bat", "Spitroast Bear",
            "Spitroast Beaver", "Spitroast Beef", "Spitroast Bog Turtle",
            "Spitroast Boreworm", "Spitroast Bream", "Spitroast Brill",
            "Spitroast Bullfinch", "Spitroast Burbot", "Spitroast Carp",
            "Spitroast Catfish", "Spitroast Cave Angler", "Spitroast Cave Louse",
            "Spitroast Cave Sculpin", "Spitroast Cavelacanth", "Spitroast Caverat",
            "Spitroast Chevon", "Spitroast Chicken", "Spitroast Chub",
            "Spitroast Cod", "Spitroast Eagle Owl", "Spitroast Eel",
            "Spitroast Fox", "Spitroast Golden Eagle", "Spitroast Goshawk",
            "Spitroast Grayling", "Spitroast Grey Seal", "Spitroast Haddock",
            "Spitroast Hedgehog", "Spitroast Herring", "Spitroast Horse",
            "Spitroast Ide", "Spitroast Lavaret", "Spitroast Lynx",
            "Spitroast Mackerel", "Spitroast Magpie", "Spitroast Mallard",
            "Spitroast Mole", "Spitroast Moose", "Spitroast Mullet",
            "Spitroast Mutton", "Spitroast Otter", "Spitroast Pale Ghostfish",
            "Spitroast Pelican", "Spitroast Perch", "Spitroast Pike",
            "Spitroast Plaice", "Spitroast Pomfret", "Spitroast Ptarmigan",
            "Spitroast Quail", "Spitroast Rabbit", "Spitroast Reindeer Venison",
            "Spitroast Roach", "Spitroast Rock Dove", "Spitroast Roe Venison",
            "Spitroast Rose Fish", "Spitroast Ruffe", "Spitroast Saithe",
            "Spitroast Salmon", "Spitroast Seagull", "Spitroast Silver Bream",
            "Spitroast Smelt", "Spitroast Squirrel", "Spitroast Stoat",
            "Spitroast Sturgeon", "Spitroast Swan", "Spitroast Tame Reindeer",
            "Spitroast Tench", "Spitroast Trout", "Spitroast Venison",
            "Spitroast Walrus", "Spitroast Whiting", "Spitroast Wild Beef",
            "Spitroast Wild Pork", "Spitroast Wildgoat", "Spitroast Wildhorse",
            "Spitroast Wolf", "Spitroast Wolverine", "Spitroast Wood Grouse",
            "Spitroast Zander", "Spitroast Zope",
            // beebreads
            "Falltime Beebread", "Springtime Beebread", "Summertime Beebread",
            "Wintertime Beebread",
            "Zesty Brill");

        expand(m);
        GENERICS = Collections.unmodifiableMap(m);
    }

    /**
     * Expands any category member that is itself a category name, recursively,
     * so that e.g. "casting material" -> "clay" pulls in all clay types.
     */
    private static void expand(Map<String, Set<String>> map) {
        boolean changed = true;
        while (changed) {
            changed = false;
            for (Map.Entry<String, Set<String>> entry : map.entrySet()) {
                Set<String> toAdd = new HashSet<>();
                for (String member : entry.getValue()) {
                    Set<String> subcat = map.get(member); // member is already lowercase
                    if (subcat != null)
                        toAdd.addAll(subcat);
                }
                if (!toAdd.isEmpty() && entry.getValue().addAll(toAdd))
                    changed = true;
            }
        }
    }

    private static void add(Map<String, Set<String>> map, String category, String... items) {
        Set<String> set = new HashSet<>(items.length * 2);
        for (String item : items)
            set.add(item.toLowerCase());
        map.put(category, set);
    }

    /**
     * Returns true if itemName (lowercased) belongs to any generic category
     * whose name contains the searchTerm (case-insensitive substring match).
     */
    public static final String STACK_SUFFIX = ", stack of";

    /**
     * Returns the alphabetically-first generic category name that contains this item,
     * or null if the item belongs to no category. Used for inventory sorting.
     */
    public static String getCategoryForSort(String itemNameLower) {
        String best = null;
        for (Map.Entry<String, Set<String>> entry : GENERICS.entrySet()) {
            if (entry.getValue().contains(itemNameLower)) {
                if (best == null || entry.getKey().compareTo(best) < 0)
                    best = entry.getKey();
            }
        }
        return best;
    }

    public static boolean matchesGeneric(String itemNameLower, String searchTermLower) {
        // Stacked items are named "Gray Clay, stack of" — strip the suffix before lookup
        String baseName = itemNameLower.endsWith(STACK_SUFFIX)
            ? itemNameLower.substring(0, itemNameLower.length() - STACK_SUFFIX.length())
            : itemNameLower;
        for (Map.Entry<String, Set<String>> entry : GENERICS.entrySet()) {
            if (entry.getKey().contains(searchTermLower)) {
                if (entry.getValue().contains(baseName)) {
                    return true;
                }
            }
        }
        return false;
    }
}
