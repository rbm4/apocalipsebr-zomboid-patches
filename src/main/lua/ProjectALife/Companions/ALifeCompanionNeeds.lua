ProjectALife = ProjectALife or {}

local Rules = {}
ProjectALife.CompanionNeeds = Rules

Rules.NEEDS = {
    hungerPerHour = 4.0, thirstPerHour = 6.5, fatiguePerHour = 4.5, restPerHour = 14,
    stressDecayPerHour = 9, eatAt = 55, drinkAt = 50, askAt = 75, tiredAt = 70,
    foodRelief = 35, drinkRelief = 45,
}

local function clamp(value, low, high)
    value = tonumber(value) or low
    if value < low then return low end
    if value > high then return high end
    return value
end

function Rules.needsAt(state, hours, sleeping)
    local n = type(state) == "table" and state.needs or nil
    hours = tonumber(hours) or 0
    if type(n) ~= "table" then
        return { hunger = 10, thirst = 10, fatigue = 10, stress = 0, atHours = hours }
    end
    local dt = math.max(0, hours - (tonumber(n.atHours) or hours))
    local s = Rules.NEEDS
    local fatigue = (tonumber(n.fatigue) or 0) + (sleeping and -s.restPerHour or s.fatiguePerHour) * dt
    return {
        hunger = clamp((tonumber(n.hunger) or 0) + s.hungerPerHour * dt, 0, 100),
        thirst = clamp((tonumber(n.thirst) or 0) + s.thirstPerHour * dt, 0, 100),
        fatigue = clamp(fatigue, 0, 100),
        stress = clamp((tonumber(n.stress) or 0) - s.stressDecayPerHour * dt, 0, 100),
        atHours = hours,
    }
end

function Rules.settleNeeds(state, hours, sleeping)
    if type(state) ~= "table" then return nil end
    state.needs = Rules.needsAt(state, hours, sleeping)
    return state.needs
end

function Rules.relieve(state, hours, kind, amount)
    local n = Rules.settleNeeds(state, hours)
    if n == nil then return false end
    if kind == "food" then n.hunger = clamp(n.hunger - (amount or Rules.NEEDS.foodRelief), 0, 100)
    elseif kind == "drink" then n.thirst = clamp(n.thirst - (amount or Rules.NEEDS.drinkRelief), 0, 100)
    elseif kind == "stress" then n.stress = clamp(n.stress - (amount or 10), 0, 100)
    elseif kind == "rest" then n.fatigue = clamp(n.fatigue - (amount or 30), 0, 100)
    else return false end
    return true
end

function Rules.addStress(state, hours, amount)
    local n = Rules.settleNeeds(state, hours)
    if n == nil then return 0 end
    n.stress = clamp(n.stress + (tonumber(amount) or 0), 0, 100)
    return n.stress
end

function Rules.needWish(needs)
    if type(needs) ~= "table" then return nil end
    local s = Rules.NEEDS
    if needs.thirst >= s.drinkAt and needs.thirst >= needs.hunger then return "drink" end
    if needs.hunger >= s.eatAt then return "food" end
    if needs.thirst >= s.drinkAt then return "drink" end
    if needs.fatigue >= s.tiredAt then return "rest" end
    return nil
end

return Rules
