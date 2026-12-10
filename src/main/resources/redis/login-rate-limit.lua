-- Login abuse protection.
--
-- KEYS:
--   1 = request IP
--   2 = request identity
--   3 = failure IP
--   4 = failure identity
--   5 = block IP
--   6 = block identity
--   7 = attempt reservation
--
-- ARGV:
--   1 = ADMIT, SUCCESS or FAILURE
--   2 = request IP threshold
--   3 = request IP window in milliseconds
--   4 = request identity threshold
--   5 = request identity window in milliseconds
--   6 = failure IP threshold
--   7 = failure IP window in milliseconds
--   8 = failure identity threshold
--   9 = failure identity window in milliseconds
--  10 = block duration in milliseconds
--
-- A protected attempt appends another seven keys and nine rule arguments.
-- Both groups are validated before any writes.
--
-- Results:
--   1 = completed
--   0 = quota exhausted
--   2 = temporarily blocked
--  -1 = invalid arguments or state
--  -2 = stale or missing reservation

local MAX_COUNTER = 2147483647
local MIN_DURATION = 1000
local MAX_DURATION = 86400000

if not ((#KEYS == 7 and #ARGV == 10) or (#KEYS == 14 and #ARGV == 19)) then
    return -1
end

local operation = ARGV[1]

if operation ~= "ADMIT"
    and operation ~= "SUCCESS"
    and operation ~= "FAILURE" then
    return -1
end

-- Every key must be independent.
local unique = {}

for i = 1, #KEYS do
    if KEYS[i] == ""
        or unique[KEYS[i]] then
        return -1
    end

    unique[KEYS[i]] = true
end

local function integer(value, minimum, maximum)

    if not value
        or string.len(value) > 10
        or not string.match(value, "^%d+$") then
        return nil
    end

    if string.len(value) > 1
        and string.sub(value, 1, 1) == "0" then
        return nil
    end

    local number = tonumber(value)

    if not number
        or number < minimum
        or number > maximum
        or number ~= math.floor(number) then
        return nil
    end

    return number
end

-- Every existing key must have a bounded expiration.
-- GET errors, including wrong Redis types, propagate
-- to the application and must fail closed.
local function readExpiringValue(key)

    local value = redis.call("GET", key)

    if not value then
        return nil, 0, true
    end

    local ttl = redis.call("PTTL", key)

    if ttl < 0 or ttl > MAX_DURATION then
        return nil, 0, false
    end

    return value, ttl, true
end

-- Validate both groups before writing so quota or state errors in one
-- group cannot cause a partial admission or settlement.
local function plan(keyOffset, argOffset)
    local keys = {}
    for i = 1, 7 do
        keys[i] = KEYS[keyOffset + i]
    end

    local generation = string.match(
        keys[7],
        ":([0-9a-f]+)$"
    )

    if not generation
        or string.len(generation) ~= 64 then
        return -1
    end

    local limits = {}
    local windows = {}

    for i = 1, 4 do

        limits[i] = integer(
            ARGV[argOffset + i * 2],
            1,
            MAX_COUNTER
        )

        windows[i] = integer(
            ARGV[argOffset + i * 2 + 1],
            MIN_DURATION,
            MAX_DURATION
        )

        if not limits[i] or not windows[i] then
            return -1
        end
    end

    local blockDuration = integer(
        ARGV[argOffset + 10],
        MIN_DURATION,
        MAX_DURATION
    )

    if not blockDuration then
        return -1
    end

    local function readRequest(index)

        local value, ttl, valid =
            readExpiringValue(keys[index])

        if not valid then
            return nil
        end

        if not value then
            return {
                exists = false,
                count = 0
            }
        end

        local count = integer(
            value,
            1,
            MAX_COUNTER
        )

        if not count then
            return nil
        end

        return {
            exists = true,
            count = count,
            ttl = ttl
        }
    end

    local function readFailure(index)

        local value, ttl, valid =
            readExpiringValue(keys[index])

        if not valid then
            return nil
        end

        if not value then
            return {
                exists = false,
                generation = generation,
                total = 0,
                failed = 0,
                ttl = windows[index]
            }
        end

        local storedGeneration,
            totalText,
            failedText = string.match(
                value,
                "^([0-9a-f]+):(%d+):(%d+)$"
            )

        if not storedGeneration
            or string.len(storedGeneration) ~= 64 then
            return nil
        end

        local total = integer(
            totalText,
            0,
            MAX_COUNTER
        )

        local failed = integer(
            failedText,
            0,
            MAX_COUNTER
        )

        if not total
            or not failed
            or failed > total
            or total > limits[index]
            or failed >= limits[index] then
            return nil
        end

        return {
            exists = true,
            generation = storedGeneration,
            total = total,
            failed = failed,
            ttl = ttl
        }
    end

    local function readBlock(index)

        local value, _, valid =
            readExpiringValue(keys[index])

        if not valid then
            return nil
        end

        if not value then
            return false
        end

        if value ~= "1" then
            return nil
        end

        return true
    end

    local function writeRequest(index, state)

        if state.exists then
            redis.call("INCR", keys[index])
        else
            redis.call(
                "SET",
                keys[index],
                "1",
                "PX",
                windows[index]
            )
        end
    end

    local function writeFailure(index, state)

        local value = state.generation
            .. ":" .. tostring(state.total)
            .. ":" .. tostring(state.failed)

        if state.exists then
            redis.call(
                "SET",
                keys[index],
                value,
                "KEEPTTL"
            )
        else
            redis.call(
                "SET",
                keys[index],
                value,
                "PX",
                state.ttl
            )
        end
    end

    local function reservationBinding(ip, identity)

        return table.concat(keys, "|", 1, 6)
            .. "|" .. ip.generation
            .. "|" .. identity.generation
    end

    -- Read and validate protection state before mutation.
    local requestIp = readRequest(1)
    local requestIdentity = readRequest(2)

    local failureIp = readFailure(3)
    local failureIdentity = readFailure(4)

    local blockedIp = readBlock(5)
    local blockedIdentity = readBlock(6)

    local reservation, reservationTtl, reservationValid =
        readExpiringValue(keys[7])

    if not requestIp
        or not requestIdentity
        or not failureIp
        or not failureIdentity
        or blockedIp == nil
        or blockedIdentity == nil
        or not reservationValid then
        return -1
    end

    -- A block and a live failure window must not coexist
    -- for the same scope.
    if (blockedIp and failureIp.exists)
        or (blockedIdentity and failureIdentity.exists) then
        return -1
    end

    if operation == "ADMIT" then

        -- Attempt identifiers must never be reused.
        if reservation then
            return -1
        end

        if blockedIp or blockedIdentity then
            return 2
        end

        if requestIp.count >= limits[1]
            or requestIdentity.count >= limits[2]
            or failureIp.total >= limits[3]
            or failureIdentity.total >= limits[4] then
            return 0
        end

        local reservationLifetime = math.min(
            failureIp.ttl,
            failureIdentity.ttl
        )

        if reservationLifetime <= 0 then
            return -1
        end

        return 1, function()
            failureIp.total = failureIp.total + 1
            failureIdentity.total = failureIdentity.total + 1

            writeRequest(1, requestIp)
            writeRequest(2, requestIdentity)

            writeFailure(3, failureIp)
            writeFailure(4, failureIdentity)

            redis.call(
                "SET",
                keys[7],
                reservationBinding(
                    failureIp,
                    failureIdentity
                ),
                "PX",
                reservationLifetime
            )

        end
    end

    -- Settlement requires a live reservation bound
    -- to both current failure-window generations.
    if not reservation
        or reservationTtl <= 0
        or not failureIp.exists
        or not failureIdentity.exists
        or failureIp.ttl <= 0
        or failureIdentity.ttl <= 0
        or reservation ~= reservationBinding(
            failureIp,
            failureIdentity
        ) then
        return -2
    end

    if blockedIp or blockedIdentity then
        return -2
    end

    if failureIp.total <= failureIp.failed
        or failureIdentity.total <= failureIdentity.failed then
        return -1
    end

    return 1, function()
        if operation == "SUCCESS" then

            -- Release only this attempt's reserved capacity.
            failureIp.total = failureIp.total - 1
            failureIdentity.total = failureIdentity.total - 1

            writeFailure(3, failureIp)
            writeFailure(4, failureIdentity)

        else

            -- Capacity was reserved during admission.
            -- Convert pending capacity into completed failure.
            failureIp.failed = failureIp.failed + 1
            failureIdentity.failed = failureIdentity.failed + 1

            local function settleFailure(index, blockIndex, state)

                if state.failed == limits[index] then

                    redis.call(
                        "SET",
                        keys[blockIndex],
                        "1",
                        "PX",
                        blockDuration
                    )

                    -- The block now replaces the failure window.
                    redis.call("DEL", keys[index])

                else
                    writeFailure(index, state)
                end
            end

            settleFailure(3, 5, failureIp)
            settleFailure(4, 6, failureIdentity)
        end

        -- A reservation is single-use.
        redis.call("DEL", keys[7])
    end
end

local globalResult, commitGlobal = plan(0, 0)
if #KEYS == 7 then
    if globalResult == 1 then
        commitGlobal()
    end
    return globalResult
end

local employeeResult, commitEmployee = plan(7, 9)
if globalResult < 0 or employeeResult < 0 then
    return math.min(globalResult, employeeResult)
end
if globalResult == 2 or employeeResult == 2 then
    return 2
end
if globalResult == 0 or employeeResult == 0 then
    return 0
end

commitGlobal()
commitEmployee()
return 1
