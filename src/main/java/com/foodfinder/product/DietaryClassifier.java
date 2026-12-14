package com.foodfinder.product;

import java.util.List;
import java.util.Set;

/** Legacy dietary exclusions only. Missing allergen codes are not proof of dietary suitability.
 * Null means unknown; false means a declared ingredient/tag rules the diet out.
 * Positive claims require verified evidence through the v1 evidence model.
 */
public final class DietaryClassifier {

    /**
     * "Meat" for the purpose of vegetarian classification = the EU Anex II
     * codes that are NOT tolerated by lacto-ovo vegetarians: fish,
     * crustaceans, molluscs. Eggs and milk are animal products but are
     * allowed in standard vegetarian diets.
     */
    private static final Set<String> MEAT_OR_FISH = Set.of(
            "fish", "crustaceans", "molluscs"
    );

    /**
     * "Animal-derived" for the purpose of vegan classification = every
     * Anex II code that comes from an animal. Eggs and milk qualify.
     */
    private static final Set<String> ANIMAL_DERIVED = Set.of(
            "eggs", "fish", "crustaceans", "molluscs", "milk"
    );

    /** Cereals containing gluten. EU 1169/2011 bundles them as "gluten". */
    private static final Set<String> GLUTEN = Set.of("gluten");

    private DietaryClassifier() {
    }

    public static Dtos_Dietary classify(List<ProductIngredient> ingredients) {
        return classify(ingredients, List.of());
    }

    /**
     * Variant that also considers the product's tag set (e.g. "meat"
     * tags for chicken/pork, since meat is not an EU allergen). Pass
     * {@code List.of()} when the caller has no tag info.
     */
    public static Dtos_Dietary classify(List<ProductIngredient> ingredients, List<String> tags) {
        boolean hasMeat = false;
        boolean hasAnimal = false;
        boolean hasGluten = false;
        if (ingredients != null) {
            for (ProductIngredient i : ingredients) {
                String code = i.getAllergenCode();
                if (code == null) {
                    continue;
                }
                String norm = code.toLowerCase();
                if (MEAT_OR_FISH.contains(norm)) {
                    hasMeat = true;
                }
                if (ANIMAL_DERIVED.contains(norm)) {
                    hasAnimal = true;
                }
                if (GLUTEN.contains(norm)) {
                    hasGluten = true;
                }
            }
        }
        if (tags != null) {
            for (String t : tags) {
                if (t == null) {
                    continue;
                }
                String norm = t.trim().toLowerCase();
                boolean nonMeatSectionTag = norm.equals("meatless") || norm.equals("meat-free")
                        || norm.equals("meat-the-burgers") || norm.equals("meat-up");
                if ((!nonMeatSectionTag && (norm.equals("meat") || norm.startsWith("meat-"))) || norm.equals("fish")) {
                    hasMeat = true;
                    hasAnimal = true;
                }
            }
        }
        return new Dtos_Dietary(
                hasAnimal ? Boolean.FALSE : null,
                hasMeat ? Boolean.FALSE : null,
                hasGluten ? Boolean.FALSE : null);
    }

    /**
     * DTO mirror, defined here to keep the classifier's signature
     * stable and the Dtos class from pulling in JPA types.
     */
    public record Dtos_Dietary(Boolean vegan, Boolean vegetarian, Boolean glutenFree) {
    }
}
